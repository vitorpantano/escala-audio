package com.escala.intercom.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Motor de áudio full-duplex para voz: PCM 16-bit, 16 kHz, mono, quadros de 20 ms.
 *
 * - Captura com [AudioRecord] (VOICE_COMMUNICATION) + AEC/NS nativos + filtro passa-altas
 *   (corta o ronco grave do vento e do motor) + ganho de microfone.
 * - Reprodução com [AudioTrack] (USAGE_VOICE_COMMUNICATION) alimentado por um buffer
 *   anti-jitter com limite de latência + ganho de saída.
 * - Bipes de confirmação são mixados no mesmo AudioTrack, logo saem no fone do capacete.
 */
class AudioEngine(
    private val onCapturedFrame: (pcm: ByteArray, length: Int) -> Unit,
    private val onFatalError: (message: String) -> Unit
) {

    @Volatile var transmitting = false
    @Volatile var outputGain = 1.5f
    @Volatile var micGain = 1.0f

    @Volatile private var running = false
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    private val playbackQueue = ArrayBlockingQueue<ByteArray>(MAX_JITTER_FRAMES * 2)
    private val toneQueue = ArrayBlockingQueue<ShortArray>(4)

    val isRunning: Boolean get() = running

    // ------------------------------------------------------------------ Ciclo de vida

    /**
     * Inicia captura e reprodução. Requer RECORD_AUDIO concedida.
     * Lança [IllegalStateException] se o hardware não puder ser inicializado.
     */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(preferredInput: AudioDeviceInfo?, preferredOutput: AudioDeviceInfo?) {
        if (running) return

        val minRec = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_IN, ENCODING)
        val minPlay = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_OUT, ENCODING)
        check(minRec > 0 && minPlay > 0) { "Formato de áudio 16 kHz mono não suportado" }

        val rec = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(CHANNEL_IN)
                    .setEncoding(ENCODING)
                    .build()
            )
            .setBufferSizeInBytes(max(minRec, FRAME_BYTES * 4))
            .build()
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("Falha ao inicializar o microfone")
        }

        val trk = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(CHANNEL_OUT)
                    .setEncoding(ENCODING)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(max(minPlay, FRAME_BYTES * 3))
            .build()
        if (trk.state != AudioTrack.STATE_INITIALIZED) {
            rec.release()
            trk.release()
            throw IllegalStateException("Falha ao inicializar a reprodução")
        }

        preferredInput?.let { rec.preferredDevice = it }
        preferredOutput?.let { trk.preferredDevice = it }

        attachEffects(rec.audioSessionId)

        record = rec
        track = trk
        playbackQueue.clear()
        toneQueue.clear()
        running = true

        captureThread = Thread(::captureLoop, "audio-capture").apply { start() }
        playbackThread = Thread(::playbackLoop, "audio-playback").apply { start() }
        Log.i(TAG, "Motor iniciado (rec buf=${max(minRec, FRAME_BYTES * 4)}, play buf=${trk.bufferSizeInFrames})")
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        transmitting = false
        captureThread?.let { runCatching { it.join(500) } }
        playbackThread?.let { runCatching { it.join(500) } }
        captureThread = null
        playbackThread = null

        aec?.release(); aec = null
        ns?.release(); ns = null
        agc?.release(); agc = null

        record?.let {
            runCatching { it.stop() }
            it.release()
        }
        track?.let {
            runCatching { it.pause(); it.flush(); it.stop() }
            it.release()
        }
        record = null
        track = null
        playbackQueue.clear()
        toneQueue.clear()
        Log.i(TAG, "Motor parado")
    }

    /** Reaplica o dispositivo preferido (capacete conectou/desconectou com o app rodando). */
    fun setPreferredDevices(input: AudioDeviceInfo?, output: AudioDeviceInfo?) {
        record?.preferredDevice = input
        track?.preferredDevice = output
    }

    // ------------------------------------------------------------------ Entrada de dados

    /** Quadro PCM recebido do outro celular. Chamado pela thread de leitura do Bluetooth. */
    fun enqueuePlayback(pcm: ByteArray) {
        if (!running) return
        if (!playbackQueue.offer(pcm)) {
            // Fila cheia: descarta o mais antigo para manter a latência baixa.
            playbackQueue.poll()
            playbackQueue.offer(pcm)
        }
    }

    /** Agenda um bipe de confirmação no fone. */
    fun playTone(tone: Tone) {
        if (!running) return
        toneQueue.offer(ToneSynth.render(tone, SAMPLE_RATE))
    }

    // ------------------------------------------------------------------ Threads

    private fun captureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rec = record ?: return
        val samples = ShortArray(FRAME_SAMPLES)
        val hpf = Biquad.highPass(SAMPLE_RATE, HIGH_PASS_HZ)
        try {
            rec.startRecording()
        } catch (e: IllegalStateException) {
            onFatalError("Microfone indisponível: ${e.message}")
            return
        }
        while (running) {
            val n = rec.read(samples, 0, FRAME_SAMPLES)
            if (n == AudioRecord.ERROR_DEAD_OBJECT) {
                onFatalError("O sistema encerrou a captura de áudio")
                break
            }
            if (n <= 0) continue
            if (!transmitting) {
                // Mantém o filtro "aquecido" para não gerar transiente ao ligar.
                for (i in 0 until n) hpf.process(samples[i].toFloat())
                continue
            }
            val gain = micGain
            val bytes = ByteArray(n * 2)
            for (i in 0 until n) {
                val v = clip(hpf.process(samples[i].toFloat()) * gain)
                bytes[2 * i] = (v and 0xFF).toByte()
                bytes[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
            }
            onCapturedFrame(bytes, bytes.size)
        }
    }

    private fun playbackLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val trk = track ?: return
        val out = ShortArray(FRAME_SAMPLES)
        var tone: ShortArray? = null
        var tonePos = 0
        var buffering = true
        try {
            trk.play()
        } catch (e: IllegalStateException) {
            onFatalError("Saída de áudio indisponível: ${e.message}")
            return
        }
        while (running) {
            // Controle de latência: se acumulou demais, descarta até o alvo.
            if (playbackQueue.size > MAX_JITTER_FRAMES) {
                while (playbackQueue.size > TARGET_JITTER_FRAMES) playbackQueue.poll()
            }
            // Após um esvaziamento, espera um pequeno colchão antes de voltar a tocar.
            if (buffering && playbackQueue.size >= TARGET_JITTER_FRAMES) buffering = false
            val frame = if (buffering) null else playbackQueue.poll()
            if (frame == null && !buffering) buffering = true

            val gain = outputGain
            if (frame != null) {
                val count = minOf(frame.size / 2, FRAME_SAMPLES)
                for (i in 0 until count) {
                    val s = ((frame[2 * i + 1].toInt() shl 8) or (frame[2 * i].toInt() and 0xFF)).toShort()
                    out[i] = clip(s * gain).toShort()
                }
                for (i in count until FRAME_SAMPLES) out[i] = 0
            } else {
                out.fill(0)
            }

            // Mixagem do bipe (sem ganho do usuário, para manter o volume de confirmação estável).
            if (tone == null) {
                tone = toneQueue.poll()
                tonePos = 0
            }
            tone?.let { t ->
                var i = 0
                while (i < FRAME_SAMPLES && tonePos < t.size) {
                    out[i] = clip(out[i] + t[tonePos].toFloat()).toShort()
                    i++
                    tonePos++
                }
                if (tonePos >= t.size) tone = null
            }

            // write() em modo bloqueante cadencia este laço em tempo real (20 ms por volta).
            val written = trk.write(out, 0, FRAME_SAMPLES)
            if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                onFatalError("O sistema encerrou a reprodução de áudio")
                break
            }
        }
    }

    // ------------------------------------------------------------------ Efeitos

    private fun attachEffects(sessionId: Int) {
        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching { AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } }.getOrNull()
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
        }
        // AGC desligado: o ganho é controlado pelo usuário e o AGC amplificaria o ruído de vento.
        if (AutomaticGainControl.isAvailable()) {
            agc = runCatching { AutomaticGainControl.create(sessionId)?.apply { enabled = false } }.getOrNull()
        }
        Log.i(TAG, "AEC=${aec?.enabled ?: "n/d"} NS=${ns?.enabled ?: "n/d"}")
    }

    // ------------------------------------------------------------------ DSP

    private fun clip(v: Float): Int = v.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())

    /** Filtro biquad (RBJ cookbook), usado como passa-altas de 2ª ordem. */
    private class Biquad(
        private val b0: Float, private val b1: Float, private val b2: Float,
        private val a1: Float, private val a2: Float
    ) {
        private var x1 = 0f
        private var x2 = 0f
        private var y1 = 0f
        private var y2 = 0f

        fun process(x: Float): Float {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x
            y2 = y1; y1 = y
            return y
        }

        companion object {
            fun highPass(sampleRate: Int, cutoffHz: Double, q: Double = 1.0 / sqrt(2.0)): Biquad {
                val w0 = 2.0 * PI * cutoffHz / sampleRate
                val alpha = sin(w0) / (2.0 * q)
                val cosW0 = cos(w0)
                val a0 = 1.0 + alpha
                return Biquad(
                    b0 = (((1.0 + cosW0) / 2.0) / a0).toFloat(),
                    b1 = ((-(1.0 + cosW0)) / a0).toFloat(),
                    b2 = (((1.0 + cosW0) / 2.0) / a0).toFloat(),
                    a1 = ((-2.0 * cosW0) / a0).toFloat(),
                    a2 = ((1.0 - alpha) / a0).toFloat()
                )
            }
        }
    }

    companion object {
        private const val TAG = "AudioEngine"

        const val SAMPLE_RATE = 16_000
        const val FRAME_MS = 20
        const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000 // 320 amostras
        const val FRAME_BYTES = FRAME_SAMPLES * 2 // 640 bytes → 32 kB/s (256 kbit/s)

        private const val CHANNEL_IN = AudioFormat.CHANNEL_IN_MONO
        private const val CHANNEL_OUT = AudioFormat.CHANNEL_OUT_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

        /** Alvo do buffer anti-jitter: 3 quadros = 60 ms. */
        private const val TARGET_JITTER_FRAMES = 3

        /** Acima disso (160 ms) descartamos áudio velho. */
        private const val MAX_JITTER_FRAMES = 8

        /** Corte do passa-altas contra vento/motor (voz útil começa ~200 Hz). */
        private const val HIGH_PASS_HZ = 150.0
    }
}
