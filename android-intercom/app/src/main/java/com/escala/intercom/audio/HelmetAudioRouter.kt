package com.escala.intercom.audio

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.escala.intercom.data.AudioRoute

/**
 * Força microfone e alto-falantes da comunicação para o fone Bluetooth (HFP/SCO) do capacete.
 *
 * - Android 12+ (API 31): [AudioManager.setCommunicationDevice] com o dispositivo SCO/BLE headset.
 * - Android 8 a 11: [AudioManager.startBluetoothSco] + monitoramento do estado SCO.
 *
 * Também reage à conexão/desconexão do capacete com o app já rodando.
 */
class HelmetAudioRouter(
    context: Context,
    private val onRouteChanged: (route: AudioRoute, deviceName: String?) -> Unit
) {

    private val appContext = context.applicationContext
    private val audioManager: AudioManager = appContext.getSystemService(AudioManager::class.java)!!
    private val mainHandler = Handler(Looper.getMainLooper())

    private var active = false
    private var previousMode = AudioManager.MODE_NORMAL
    private var focusRequest: AudioFocusRequest? = null
    private var scoReceiverRegistered = false
    private var scoRetries = 0
    private var commDeviceListener: Any? = null

    @Volatile var currentRoute: AudioRoute = AudioRoute.NONE
        private set

    /** Dispositivo de entrada SCO a ser usado como "preferred device" do AudioRecord. */
    val helmetInputDevice: AudioDeviceInfo?
        get() = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            } else null

    /** Dispositivo de saída SCO a ser usado como "preferred device" do AudioTrack. */
    val helmetOutputDevice: AudioDeviceInfo?
        get() = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            } else null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (active && addedDevices.any { it.isHelmetCandidate() } && currentRoute != AudioRoute.HELMET_BLUETOOTH) {
                Log.i(TAG, "Fone Bluetooth apareceu, roteando")
                mainHandler.postDelayed({ if (active) routeToHelmet() }, 500)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (active && removedDevices.any { it.isHelmetCandidate() }) {
                Log.i(TAG, "Fone Bluetooth removido")
                publish(AudioRoute.PHONE_FALLBACK, null)
            }
        }
    }

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val state = intent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ?: return
            when (state) {
                AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                    scoRetries = 0
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = true
                    publish(AudioRoute.HELMET_BLUETOOTH, helmetOutputDevice?.productName?.toString())
                }
                AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                    if (!active) return
                    publish(AudioRoute.PHONE_FALLBACK, null)
                    // O link SCO pode cair (ex.: capacete atende outra função). Tenta de novo.
                    if (scoRetries < MAX_SCO_RETRIES) {
                        scoRetries++
                        mainHandler.postDelayed({ if (active) startScoLegacy() }, SCO_RETRY_DELAY_MS)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ API

    /** Entra em modo de comunicação e direciona o áudio ao capacete. Chamar na main thread. */
    fun start() {
        if (active) return
        active = true
        scoRetries = 0
        previousMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        requestFocus()
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerCommDeviceListener()
        } else {
            registerScoReceiver()
        }
        routeToHelmet()
    }

    /** Restaura o roteamento padrão do sistema. */
    fun stop() {
        if (!active) return
        active = false
        mainHandler.removeCallbacksAndMessages(null)
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            unregisterCommDeviceListener()
            audioManager.clearCommunicationDevice()
        } else {
            stopScoLegacy()
            unregisterScoReceiver()
        }
        abandonFocus()
        audioManager.mode = if (previousMode == AudioManager.MODE_IN_COMMUNICATION) {
            AudioManager.MODE_NORMAL
        } else {
            previousMode
        }
        publish(AudioRoute.NONE, null)
    }

    /** Força uma nova tentativa de rota (ex.: botão "Reaplicar rota" ou após reconexão). */
    fun reroute() {
        if (active) routeToHelmet()
    }

    // ------------------------------------------------------------------ Roteamento

    private fun routeToHelmet() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            routeApi31()
        } else {
            startScoLegacy()
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun routeApi31() {
        val candidates = audioManager.availableCommunicationDevices
        val helmet = candidates.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: candidates.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
        if (helmet == null) {
            Log.w(TAG, "Nenhum fone Bluetooth de comunicação disponível")
            publish(AudioRoute.PHONE_FALLBACK, null)
            return
        }
        val ok = audioManager.setCommunicationDevice(helmet)
        Log.i(TAG, "setCommunicationDevice(${helmet.productName}) = $ok")
        if (ok) {
            publish(AudioRoute.HELMET_BLUETOOTH, helmet.productName?.toString())
        } else {
            publish(AudioRoute.PHONE_FALLBACK, null)
            if (scoRetries < MAX_SCO_RETRIES) {
                scoRetries++
                mainHandler.postDelayed({ if (active) routeApi31() }, SCO_RETRY_DELAY_MS)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerCommDeviceListener() {
        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            if (!active) return@OnCommunicationDeviceChangedListener
            if (device != null && device.isHelmetCandidate()) {
                publish(AudioRoute.HELMET_BLUETOOTH, device.productName?.toString())
            } else {
                publish(AudioRoute.PHONE_FALLBACK, null)
            }
        }
        audioManager.addOnCommunicationDeviceChangedListener(ContextCompat.getMainExecutor(appContext), listener)
        commDeviceListener = listener
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun unregisterCommDeviceListener() {
        (commDeviceListener as? AudioManager.OnCommunicationDeviceChangedListener)?.let {
            audioManager.removeOnCommunicationDeviceChangedListener(it)
        }
        commDeviceListener = null
    }

    @Suppress("DEPRECATION")
    private fun startScoLegacy() {
        if (!audioManager.isBluetoothScoAvailableOffCall) {
            Log.w(TAG, "SCO fora de chamada não suportado neste aparelho")
            publish(AudioRoute.PHONE_FALLBACK, null)
            return
        }
        try {
            audioManager.startBluetoothSco()
            audioManager.isBluetoothScoOn = true
        } catch (e: Exception) {
            Log.e(TAG, "startBluetoothSco falhou", e)
            publish(AudioRoute.PHONE_FALLBACK, null)
        }
    }

    @Suppress("DEPRECATION")
    private fun stopScoLegacy() {
        try {
            audioManager.isBluetoothScoOn = false
            audioManager.stopBluetoothSco()
        } catch (e: Exception) {
            Log.w(TAG, "stopBluetoothSco falhou", e)
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerScoReceiver() {
        if (scoReceiverRegistered) return
        ContextCompat.registerReceiver(
            appContext,
            scoReceiver,
            IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
            ContextCompat.RECEIVER_EXPORTED
        )
        scoReceiverRegistered = true
    }

    private fun unregisterScoReceiver() {
        if (!scoReceiverRegistered) return
        runCatching { appContext.unregisterReceiver(scoReceiver) }
        scoReceiverRegistered = false
    }

    // ------------------------------------------------------------------ Foco de áudio

    private fun requestFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        // GAIN_TRANSIENT_MAY_DUCK: música abaixa, mas apps de navegação continuam falando.
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener({ }, mainHandler)
            .build()
        audioManager.requestAudioFocus(request)
        focusRequest = request
    }

    private fun abandonFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    // ------------------------------------------------------------------ Utilitários

    private fun publish(route: AudioRoute, name: String?) {
        currentRoute = route
        onRouteChanged(route, name)
    }

    private fun AudioDeviceInfo.isHelmetCandidate(): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    companion object {
        private const val TAG = "HelmetRouter"
        private const val MAX_SCO_RETRIES = 5
        private const val SCO_RETRY_DELAY_MS = 2000L
    }
}
