package com.escala.intercom.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.escala.intercom.IntercomApp
import com.escala.intercom.MainActivity
import com.escala.intercom.R
import com.escala.intercom.audio.AudioEngine
import com.escala.intercom.audio.HelmetAudioRouter
import com.escala.intercom.audio.Tone
import com.escala.intercom.bluetooth.BluetoothLinkManager
import com.escala.intercom.data.AudioRoute
import com.escala.intercom.data.IntercomSettings
import com.escala.intercom.data.IntercomStateHolder
import com.escala.intercom.data.IntercomUiState
import com.escala.intercom.data.LinkState
import com.escala.intercom.data.Role
import com.escala.intercom.data.TalkMode
import com.escala.intercom.overlay.OverlayController
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Serviço em primeiro plano (microphone | connectedDevice) que orquestra:
 * link Bluetooth com o outro celular, roteamento para o capacete, motor de áudio,
 * bipes de confirmação e o botão flutuante.
 */
class IntercomService : LifecycleService(), BluetoothLinkManager.Listener, OverlayController.Callbacks {

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var link: BluetoothLinkManager
    private lateinit var router: HelmetAudioRouter
    private lateinit var engine: AudioEngine
    private lateinit var overlay: OverlayController
    private var wakeLock: PowerManager.WakeLock? = null
    private var isForeground = false

    private val stopAudioRunnable = Runnable { stopAudio() }
    private val linkUpToneRunnable = Runnable { beep(Tone.LINK_UP) }

    // ------------------------------------------------------------------ Ciclo de vida

    override fun onCreate() {
        super.onCreate()
        IntercomSettings.init(this)

        link = BluetoothLinkManager(this, this)
        router = HelmetAudioRouter(this) { route, name -> onAudioRouteChanged(route, name) }
        engine = AudioEngine(
            onCapturedFrame = { pcm, len -> link.sendAudio(pcm, len) },
            onFatalError = { msg -> mainHandler.post { onAudioFatal(msg) } }
        )
        overlay = OverlayController(this, this)

        IntercomStateHolder.update { it.copy(serviceRunning = true) }
        observeSettingsAndState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!ensureForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_START_HOST -> startHost()
            ACTION_CONNECT -> intent.getStringExtra(EXTRA_ADDRESS)?.let { startClient(it) }
            ACTION_TOGGLE_TALK -> onToggleTalk()
            ACTION_SET_TALK -> setTransmitting(intent.getBooleanExtra(EXTRA_TALK, false))
            ACTION_DISCONNECT -> disconnect()
            ACTION_STOP -> {
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_REROUTE -> router.reroute()
            ACTION_REFRESH_OVERLAY -> applyOverlay(IntercomSettings.overlayEnabled.value)
            null -> {
                // Reiniciado pelo sistema (START_STICKY): retoma a última função conhecida.
                val address = IntercomSettings.peerAddress.value
                when {
                    IntercomStateHolder.state.value.role != Role.NONE -> Unit
                    IntercomSettings.lastRole == Role.HOST -> startHost()
                    IntercomSettings.lastRole == Role.CLIENT && address != null -> startClient(address)
                    else -> {
                        shutdown()
                        return START_NOT_STICKY
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        link.stop()
        stopAudio()
        overlay.hide()
        releaseWakeLock()
        IntercomStateHolder.reset()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ Foreground

    private fun ensureForeground(): Boolean {
        if (isForeground) return true
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val hasBt = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic || !hasBt) {
            IntercomStateHolder.update { it.copy(lastError = "Permissões de microfone/Bluetooth ausentes") }
            return false
        }
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(IntercomStateHolder.state.value), types)
            isForeground = true
            true
        } catch (e: Exception) {
            // Ex.: ForegroundServiceStartNotAllowedException ao iniciar do segundo plano.
            Log.e(TAG, "startForeground falhou", e)
            IntercomStateHolder.update { it.copy(lastError = "Não foi possível iniciar o serviço: ${e.message}") }
            false
        }
    }

    private fun buildNotification(state: IntercomUiState): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggle = PendingIntent.getService(
            this, 1,
            Intent(this, IntercomService::class.java).setAction(ACTION_TOGGLE_TALK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 2,
            Intent(this, IntercomService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = when (state.linkState) {
            LinkState.IDLE -> "Intercomunicador parado"
            LinkState.LISTENING -> "Aguardando o outro celular (Host)"
            LinkState.CONNECTING -> "Conectando a ${state.peerName ?: "…"}"
            LinkState.RECONNECTING -> "Sinal perdido, reconectando…"
            LinkState.CONNECTED ->
                if (state.transmitting) "AO VIVO com ${state.peerName}" else "Conectado a ${state.peerName} (mudo)"
        }
        val route = when (state.audioRoute) {
            AudioRoute.HELMET_BLUETOOTH -> "Áudio no capacete: ${state.helmetName ?: "Bluetooth"}"
            AudioRoute.PHONE_FALLBACK -> "Capacete não encontrado: usando o celular"
            AudioRoute.NONE -> "Áudio inativo"
        }
        val builder = NotificationCompat.Builder(this, IntercomApp.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(route)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (state.isConnected) {
            builder.addAction(0, getString(R.string.notification_action_talk), toggle)
        }
        builder.addAction(0, getString(R.string.notification_action_stop), stop)
        return builder.build()
    }

    @SuppressLint("MissingPermission")
    private fun updateNotification(state: IntercomUiState) {
        if (!isForeground) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(state)) }
    }

    // ------------------------------------------------------------------ Observadores

    private fun observeSettingsAndState() {
        lifecycleScope.launch {
            IntercomSettings.outputGain.collect { engine.outputGain = it }
        }
        lifecycleScope.launch {
            IntercomSettings.micGain.collect { engine.micGain = it }
        }
        lifecycleScope.launch {
            // Ao trocar de Toggle para PTT, não deixar o microfone aberto "preso".
            IntercomSettings.talkMode.collect { mode ->
                if (mode == TalkMode.PUSH_TO_TALK && engine.transmitting) setTransmitting(false)
            }
        }
        lifecycleScope.launch {
            IntercomSettings.overlayEnabled.collect { applyOverlay(it) }
        }
        lifecycleScope.launch {
            combine(IntercomStateHolder.state, IntercomSettings.talkMode) { s, m -> s to m }
                .collect { (s, m) -> overlay.render(s, m) }
        }
        lifecycleScope.launch {
            IntercomStateHolder.state
                .map { NotificationKey(it.linkState, it.transmitting, it.peerName, it.audioRoute, it.helmetName) }
                .distinctUntilChanged()
                .collect { updateNotification(IntercomStateHolder.state.value) }
        }
    }

    private fun applyOverlay(enabled: Boolean) {
        if (enabled) {
            if (overlay.show()) {
                overlay.render(IntercomStateHolder.state.value, IntercomSettings.talkMode.value)
            }
        } else {
            overlay.hide()
        }
        IntercomStateHolder.update { it.copy(overlayVisible = overlay.isShowing) }
    }

    private data class NotificationKey(
        val link: LinkState,
        val tx: Boolean,
        val peer: String?,
        val route: AudioRoute,
        val helmet: String?
    )

    // ------------------------------------------------------------------ Comandos

    private fun startHost() {
        link.stop()
        IntercomStateHolder.update {
            it.copy(role = Role.HOST, transmitting = false, peerTransmitting = false, lastError = null)
        }
        IntercomSettings.lastRole = Role.HOST
        acquireWakeLock()
        link.startHost()
    }

    private fun startClient(address: String) {
        link.stop()
        IntercomSettings.setPeerAddress(address)
        IntercomStateHolder.update {
            it.copy(role = Role.CLIENT, transmitting = false, peerTransmitting = false, lastError = null)
        }
        IntercomSettings.lastRole = Role.CLIENT
        acquireWakeLock()
        link.startClient(address)
    }

    private fun disconnect() {
        IntercomSettings.lastRole = Role.NONE
        link.stop()
        mainHandler.removeCallbacks(linkUpToneRunnable)
        stopAudio()
        releaseWakeLock()
        IntercomStateHolder.update {
            it.copy(role = Role.NONE, linkState = LinkState.IDLE, peerName = null,
                transmitting = false, peerTransmitting = false)
        }
    }

    private fun shutdown() {
        disconnect()
        overlay.hide()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        isForeground = false
        stopSelf()
    }

    override fun onToggleTalk() {
        setTransmitting(!engine.transmitting)
    }

    override fun onPushToTalk(pressed: Boolean) {
        setTransmitting(pressed)
    }

    private fun setTransmitting(on: Boolean) {
        val state = IntercomStateHolder.state.value
        if (on && !state.isConnected) {
            // Sem link: avisa com o bipe grave em vez de ficar em silêncio.
            beep(Tone.LINK_DOWN)
            return
        }
        if (engine.transmitting == on) return
        engine.transmitting = on
        link.sendTalkState(on)
        IntercomStateHolder.update { it.copy(transmitting = on) }
        beep(if (on) Tone.TALK_ON else Tone.TALK_OFF)
    }

    // ------------------------------------------------------------------ Áudio

    private fun startAudio() {
        mainHandler.removeCallbacks(stopAudioRunnable)
        if (engine.isRunning) return
        router.start()
        try {
            engine.start(router.helmetInputDevice, router.helmetOutputDevice)
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao iniciar áudio", e)
            router.stop()
            IntercomStateHolder.update { it.copy(lastError = e.message ?: "Falha ao iniciar áudio") }
        }
    }

    private fun stopAudio() {
        mainHandler.removeCallbacks(stopAudioRunnable)
        engine.stop()
        router.stop()
    }

    private fun onAudioRouteChanged(route: AudioRoute, name: String?) {
        IntercomStateHolder.update { it.copy(audioRoute = route, helmetName = name) }
        if (engine.isRunning) {
            engine.setPreferredDevices(router.helmetInputDevice, router.helmetOutputDevice)
        }
    }

    private fun onAudioFatal(message: String) {
        IntercomStateHolder.update { it.copy(lastError = message, transmitting = false) }
        // Tenta reconstruir o pipeline de áudio se o link ainda estiver de pé.
        stopAudio()
        if (IntercomStateHolder.state.value.isConnected) {
            mainHandler.postDelayed({ if (link.isConnected) startAudio() }, 1000)
        }
    }

    /**
     * Bipe de confirmação. Com o motor rodando, é mixado no AudioTrack (sai no capacete com certeza);
     * caso contrário usa [ToneGenerator] no fluxo de chamada.
     */
    private fun beep(tone: Tone) {
        if (!IntercomSettings.beepsEnabled.value) return
        if (engine.isRunning) {
            engine.playTone(tone)
            return
        }
        val toneType = when (tone) {
            Tone.TALK_ON -> ToneGenerator.TONE_PROP_BEEP
            Tone.TALK_OFF -> ToneGenerator.TONE_PROP_ACK
            Tone.LINK_UP -> ToneGenerator.TONE_PROP_PROMPT
            Tone.LINK_DOWN -> ToneGenerator.TONE_SUP_ERROR
            Tone.PEER_TALK -> ToneGenerator.TONE_PROP_BEEP2
        }
        try {
            val gen = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70)
            gen.startTone(toneType, 250)
            mainHandler.postDelayed({ gen.release() }, 600)
        } catch (e: RuntimeException) {
            Log.w(TAG, "ToneGenerator indisponível", e)
        }
    }

    // ------------------------------------------------------------------ BluetoothLinkManager.Listener
    // Chamado em threads de Bluetooth: tudo que mexe em áudio/UI vai para a main thread.

    override fun onLinkStateChanged(state: LinkState, peerName: String?) {
        mainHandler.post { handleLinkState(state, peerName) }
    }

    private fun handleLinkState(state: LinkState, peerName: String?) {
        val previous = IntercomStateHolder.state.value.linkState
        IntercomStateHolder.update {
            it.copy(
                linkState = state,
                peerName = peerName ?: it.peerName,
                transmitting = if (state == LinkState.CONNECTED) it.transmitting else false,
                peerTransmitting = if (state == LinkState.CONNECTED) it.peerTransmitting else false,
                lastError = if (state == LinkState.CONNECTED) null else it.lastError
            )
        }
        when {
            state == LinkState.CONNECTED && previous != LinkState.CONNECTED -> {
                startAudio()
                engine.transmitting = false
                // O SCO leva ~1 s para abrir; atrasa o bipe para que seja ouvido no capacete.
                mainHandler.removeCallbacks(linkUpToneRunnable)
                mainHandler.postDelayed(linkUpToneRunnable, LINK_UP_TONE_DELAY_MS)
            }
            previous == LinkState.CONNECTED && state != LinkState.CONNECTED -> {
                engine.transmitting = false
                mainHandler.removeCallbacks(linkUpToneRunnable)
                beep(Tone.LINK_DOWN)
                // Mantém o SCO aberto por um tempo: se o sinal voltar logo, não há "clique" de reabertura.
                mainHandler.removeCallbacks(stopAudioRunnable)
                if (state == LinkState.IDLE) {
                    mainHandler.postDelayed(stopAudioRunnable, 800)
                } else {
                    mainHandler.postDelayed(stopAudioRunnable, AUDIO_GRACE_MS)
                }
            }
        }
    }

    override fun onAudioFrame(pcm: ByteArray) {
        engine.enqueuePlayback(pcm)
    }

    override fun onPeerTalkStateChanged(talking: Boolean) {
        mainHandler.post {
            val before = IntercomStateHolder.state.value.peerTransmitting
            IntercomStateHolder.update { it.copy(peerTransmitting = talking) }
            if (talking && !before && IntercomStateHolder.state.value.isConnected) beep(Tone.PEER_TALK)
        }
    }

    override fun onLinkError(message: String) {
        mainHandler.post { IntercomStateHolder.update { it.copy(lastError = message) } }
    }

    // ------------------------------------------------------------------ Wake lock

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HelmetIntercom:link").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    companion object {
        private const val TAG = "IntercomService"
        private const val NOTIFICATION_ID = 42

        private const val LINK_UP_TONE_DELAY_MS = 1200L
        private const val AUDIO_GRACE_MS = 30_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 8L * 60 * 60 * 1000 // 8 h de viagem

        const val ACTION_START_HOST = "com.escala.intercom.START_HOST"
        const val ACTION_CONNECT = "com.escala.intercom.CONNECT"
        const val ACTION_TOGGLE_TALK = "com.escala.intercom.TOGGLE_TALK"
        const val ACTION_SET_TALK = "com.escala.intercom.SET_TALK"
        const val ACTION_DISCONNECT = "com.escala.intercom.DISCONNECT"
        const val ACTION_STOP = "com.escala.intercom.STOP"
        const val ACTION_REROUTE = "com.escala.intercom.REROUTE"
        const val ACTION_REFRESH_OVERLAY = "com.escala.intercom.REFRESH_OVERLAY"

        const val EXTRA_ADDRESS = "address"
        const val EXTRA_TALK = "talk"

        fun startHost(context: Context) =
            ContextCompat.startForegroundService(context, intent(context, ACTION_START_HOST))

        fun connect(context: Context, address: String) =
            ContextCompat.startForegroundService(
                context, intent(context, ACTION_CONNECT).putExtra(EXTRA_ADDRESS, address)
            )

        /** Comandos para um serviço já em execução (a UI só os oferece nesse caso). */
        fun send(context: Context, action: String, configure: Intent.() -> Unit = {}) {
            context.startService(intent(context, action).apply(configure))
        }

        private fun intent(context: Context, action: String) =
            Intent(context, IntercomService::class.java).setAction(action)
    }
}
