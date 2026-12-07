package com.escala.intercom.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.escala.intercom.data.LinkState
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Link ponto a ponto entre os dois celulares via Bluetooth Classic RFCOMM (SPP).
 *
 * Protocolo binário com quadros:
 * ```
 * [0xA5][tipo:1][tamanho:2 big-endian][payload:tamanho]
 * ```
 * - [TYPE_HELLO]  payload = versão do protocolo (1 byte)
 * - [TYPE_AUDIO]  payload = PCM 16-bit little-endian, 16 kHz, mono (20 ms = 640 bytes)
 * - [TYPE_PING]/[TYPE_PONG] heartbeat sem payload
 * - [TYPE_TALK]   payload = 1 byte (1 = outro lado começou a transmitir, 0 = parou)
 *
 * Reconexão automática: o Host volta para accept() e o Cliente tenta reconectar
 * com backoff progressivo enquanto [stop] não for chamado.
 */
@SuppressLint("MissingPermission") // Permissões verificadas pela UI antes de iniciar o serviço.
class BluetoothLinkManager(
    context: Context,
    private val listener: Listener
) {

    interface Listener {
        fun onLinkStateChanged(state: LinkState, peerName: String?)
        fun onAudioFrame(pcm: ByteArray)
        fun onPeerTalkStateChanged(talking: Boolean)
        fun onLinkError(message: String)
    }

    private val adapter: BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    @Volatile private var running = false
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var activeSession: Session? = null
    @Volatile private var pendingSocket: BluetoothSocket? = null
    private var supervisor: Thread? = null

    /** Incrementado a cada start/stop para que threads antigas não publiquem estado. */
    private val generation = AtomicInteger(0)

    val isConnected: Boolean get() = activeSession?.isOpen == true

    // ------------------------------------------------------------------ API pública

    /** Modo Host: abre um servidor RFCOMM e aceita um cliente por vez. */
    @Synchronized
    fun startHost() {
        stopInternal()
        val btAdapter = adapter ?: run { listener.onLinkError("Bluetooth indisponível"); return }
        running = true
        val gen = generation.incrementAndGet()
        supervisor = Thread({ hostLoop(btAdapter, gen) }, "bt-host").apply { start() }
    }

    /** Modo Cliente: conecta ao Host [address] e reconecta automaticamente se cair. */
    @Synchronized
    fun startClient(address: String) {
        stopInternal()
        val btAdapter = adapter ?: run { listener.onLinkError("Bluetooth indisponível"); return }
        if (!BluetoothAdapter.checkBluetoothAddress(address)) {
            listener.onLinkError("Endereço Bluetooth inválido: $address")
            return
        }
        val device = btAdapter.getRemoteDevice(address)
        running = true
        val gen = generation.incrementAndGet()
        supervisor = Thread({ clientLoop(btAdapter, device, gen) }, "bt-client").apply { start() }
    }

    @Synchronized
    fun stop() {
        stopInternal()
        listener.onLinkStateChanged(LinkState.IDLE, null)
    }

    /** Envia um quadro de áudio. Retorna false se não houver link ou se o quadro foi descartado. */
    fun sendAudio(pcm: ByteArray, length: Int = pcm.size): Boolean {
        val session = activeSession ?: return false
        return session.enqueue(TYPE_AUDIO, pcm, length, droppable = true)
    }

    fun sendTalkState(talking: Boolean) {
        activeSession?.enqueue(TYPE_TALK, byteArrayOf(if (talking) 1 else 0), 1, droppable = false)
    }

    // ------------------------------------------------------------------ Loops de conexão

    private fun hostLoop(btAdapter: BluetoothAdapter, gen: Int) {
        var everConnected = false
        var failures = 0
        while (isCurrent(gen)) {
            publishState(gen, if (everConnected) LinkState.RECONNECTING else LinkState.LISTENING, null)
            var server: BluetoothServerSocket? = null
            try {
                if (!btAdapter.isEnabled) throw IOException("Bluetooth desligado")
                server = btAdapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
                serverSocket = server
                val socket = server.accept() // bloqueia até um cliente conectar
                // Apenas um par por vez: fecha o servidor durante a sessão.
                closeQuietly(server)
                serverSocket = null
                failures = 0
                everConnected = true
                runSession(socket, gen)
            } catch (e: IOException) {
                if (!isCurrent(gen)) break
                failures++
                Log.w(TAG, "Host: falha no accept/sessão (${e.message})")
                if (failures == 3) listener.onLinkError("Host: ${e.message ?: "erro de Bluetooth"}")
                sleepBackoff(failures)
            } catch (e: SecurityException) {
                listener.onLinkError("Permissão Bluetooth negada")
                break
            } finally {
                closeQuietly(server)
                serverSocket = null
            }
        }
    }

    private fun clientLoop(btAdapter: BluetoothAdapter, device: BluetoothDevice, gen: Int) {
        var everConnected = false
        var failures = 0
        val name = safeName(device)
        while (isCurrent(gen)) {
            publishState(gen, if (everConnected) LinkState.RECONNECTING else LinkState.CONNECTING, name)
            var socket: BluetoothSocket? = null
            try {
                if (!btAdapter.isEnabled) throw IOException("Bluetooth desligado")
                // A descoberta ativa degrada muito a conexão RFCOMM.
                runCatching { if (btAdapter.isDiscovering) btAdapter.cancelDiscovery() }
                socket = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
                pendingSocket = socket
                socket.connect() // bloqueia (timeout interno de ~12 s); stop() fecha o socket para abortar
                pendingSocket = null
                failures = 0
                everConnected = true
                runSession(socket, gen)
            } catch (e: IOException) {
                pendingSocket = null
                closeQuietly(socket)
                if (!isCurrent(gen)) break
                failures++
                Log.w(TAG, "Cliente: falha na conexão (${e.message}), tentativa $failures")
                if (failures == 3) {
                    listener.onLinkError("Não foi possível conectar a $name. O outro celular está em modo Host?")
                }
                sleepBackoff(failures)
            } catch (e: SecurityException) {
                listener.onLinkError("Permissão Bluetooth negada")
                break
            }
        }
    }

    /** Executa a sessão até o socket cair. Bloqueia a thread chamadora (leitura). */
    private fun runSession(socket: BluetoothSocket, gen: Int) {
        if (!isCurrent(gen)) {
            // Conexão concluída depois de um stop(): descarta.
            closeQuietly(socket)
            return
        }
        val session = Session(socket)
        activeSession = session
        try {
            if (!isCurrent(gen)) return // stop() chegou entre a checagem e a atribuição
            session.start()
            session.enqueue(TYPE_HELLO, byteArrayOf(PROTOCOL_VERSION), 1, droppable = false)
            publishState(gen, LinkState.CONNECTED, safeName(socket.remoteDevice))
            session.readLoop()
        } finally {
            session.close()
            if (activeSession === session) activeSession = null
            if (isCurrent(gen)) listener.onPeerTalkStateChanged(false)
        }
    }

    // ------------------------------------------------------------------ Sessão

    private inner class Session(private val socket: BluetoothSocket) {

        private val input = DataInputStream(socket.inputStream)
        private val output: OutputStream = BufferedOutputStream(socket.outputStream, 4096)
        private val outQueue = LinkedBlockingQueue<ByteArray>()
        private val queuedAudio = AtomicInteger(0)
        @Volatile private var lastRx = SystemClock.elapsedRealtime()
        @Volatile var isOpen = true
            private set
        private var writer: Thread? = null
        private var watchdog: Thread? = null

        fun start() {
            writer = Thread(::writeLoop, "bt-writer").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            watchdog = Thread(::watchdogLoop, "bt-watchdog").apply { start() }
        }

        fun enqueue(type: Byte, payload: ByteArray, length: Int, droppable: Boolean): Boolean {
            if (!isOpen) return false
            if (droppable && queuedAudio.get() >= MAX_QUEUED_AUDIO_FRAMES) {
                // Link congestionado: descartar áudio antigo é melhor que acumular latência.
                return false
            }
            val frame = ByteArray(HEADER_SIZE + length)
            frame[0] = MAGIC
            frame[1] = type
            frame[2] = ((length shr 8) and 0xFF).toByte()
            frame[3] = (length and 0xFF).toByte()
            System.arraycopy(payload, 0, frame, HEADER_SIZE, length)
            if (type == TYPE_AUDIO) queuedAudio.incrementAndGet()
            outQueue.offer(frame)
            return true
        }

        private fun writeLoop() {
            try {
                while (isOpen) {
                    val frame = outQueue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                    if (frame[1] == TYPE_AUDIO) queuedAudio.decrementAndGet()
                    output.write(frame)
                    // Agrupa quadros já enfileirados num único flush.
                    while (true) {
                        val next = outQueue.poll() ?: break
                        if (next[1] == TYPE_AUDIO) queuedAudio.decrementAndGet()
                        output.write(next)
                    }
                    output.flush()
                }
            } catch (_: InterruptedException) {
            } catch (e: IOException) {
                Log.w(TAG, "Escrita falhou: ${e.message}")
            } finally {
                close()
            }
        }

        private fun watchdogLoop() {
            try {
                while (isOpen) {
                    Thread.sleep(PING_INTERVAL_MS)
                    if (SystemClock.elapsedRealtime() - lastRx > LINK_TIMEOUT_MS) {
                        Log.w(TAG, "Sem dados há mais de ${LINK_TIMEOUT_MS} ms, derrubando sessão")
                        close()
                        break
                    }
                    enqueue(TYPE_PING, EMPTY, 0, droppable = false)
                }
            } catch (_: InterruptedException) {
            }
        }

        fun readLoop() {
            val header = ByteArray(HEADER_SIZE)
            try {
                while (isOpen) {
                    input.readFully(header)
                    if (header[0] != MAGIC) throw IOException("Quadro inválido (dessincronizado)")
                    val type = header[1]
                    val length = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
                    if (length > MAX_PAYLOAD) throw IOException("Payload grande demais: $length")
                    val payload = if (length > 0) ByteArray(length).also { input.readFully(it) } else EMPTY
                    lastRx = SystemClock.elapsedRealtime()
                    when (type) {
                        TYPE_AUDIO -> listener.onAudioFrame(payload)
                        TYPE_PING -> enqueue(TYPE_PONG, EMPTY, 0, droppable = false)
                        TYPE_PONG -> Unit
                        TYPE_TALK -> listener.onPeerTalkStateChanged(payload.isNotEmpty() && payload[0].toInt() == 1)
                        TYPE_HELLO -> {
                            if (payload.isEmpty() || payload[0] != PROTOCOL_VERSION) {
                                listener.onLinkError("Versão de protocolo diferente no outro celular")
                            }
                        }
                        else -> Log.d(TAG, "Tipo de quadro desconhecido: $type")
                    }
                }
            } catch (e: IOException) {
                if (isOpen) Log.i(TAG, "Sessão encerrada: ${e.message}")
            }
        }

        fun close() {
            if (!isOpen) return
            isOpen = false
            closeQuietly(socket)
            writer?.interrupt()
            watchdog?.interrupt()
            outQueue.clear()
        }
    }

    // ------------------------------------------------------------------ Utilitários

    private fun stopInternal() {
        running = false
        generation.incrementAndGet()
        closeQuietly(serverSocket)
        serverSocket = null
        closeQuietly(pendingSocket)
        pendingSocket = null
        activeSession?.close()
        activeSession = null
        supervisor?.let {
            it.interrupt()
            runCatching { it.join(1500) }
        }
        supervisor = null
    }

    private fun isCurrent(gen: Int) = running && generation.get() == gen

    private fun publishState(gen: Int, state: LinkState, peer: String?) {
        if (isCurrent(gen)) listener.onLinkStateChanged(state, peer)
    }

    private fun sleepBackoff(failures: Int) {
        val delay = (failures * 1000L).coerceIn(1000L, MAX_BACKOFF_MS)
        try {
            Thread.sleep(delay)
        } catch (_: InterruptedException) {
        }
    }

    private fun safeName(device: BluetoothDevice): String =
        try {
            device.name ?: device.address
        } catch (_: SecurityException) {
            device.address
        }

    private fun closeQuietly(closeable: java.io.Closeable?) {
        try {
            closeable?.close()
        } catch (_: IOException) {
        }
    }

    companion object {
        private const val TAG = "BtLink"

        /** UUID dedicado do serviço SPP deste app (o mesmo nos dois aparelhos). */
        val SERVICE_UUID: UUID = UUID.fromString("6f3c9a52-1d7e-4b8a-9c41-2e5d8f7a0b13")
        const val SERVICE_NAME = "HelmetIntercom"

        private const val PROTOCOL_VERSION: Byte = 1
        private const val MAGIC: Byte = 0xA5.toByte()
        private const val HEADER_SIZE = 4
        private const val MAX_PAYLOAD = 8192

        private const val TYPE_HELLO: Byte = 0
        private const val TYPE_AUDIO: Byte = 1
        private const val TYPE_PING: Byte = 2
        private const val TYPE_PONG: Byte = 3
        private const val TYPE_TALK: Byte = 4

        /** 8 quadros de 20 ms = 160 ms de áudio na fila de saída, no máximo. */
        private const val MAX_QUEUED_AUDIO_FRAMES = 8
        private const val PING_INTERVAL_MS = 1500L
        private const val LINK_TIMEOUT_MS = 6000L
        private const val MAX_BACKOFF_MS = 5000L

        private val EMPTY = ByteArray(0)
    }
}
