package com.escala.intercom.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class TalkMode { TOGGLE, PUSH_TO_TALK }

/**
 * Preferências persistentes expostas como StateFlow para que o serviço
 * aplique mudanças (ganho, modo) imediatamente, sem reiniciar o áudio.
 */
object IntercomSettings {

    private const val PREFS = "intercom_settings"
    private const val KEY_TALK_MODE = "talk_mode"
    private const val KEY_OUTPUT_GAIN = "output_gain"
    private const val KEY_MIC_GAIN = "mic_gain"
    private const val KEY_OVERLAY_ENABLED = "overlay_enabled"
    private const val KEY_PEER_ADDRESS = "peer_address"
    private const val KEY_OVERLAY_X = "overlay_x"
    private const val KEY_OVERLAY_Y = "overlay_y"
    private const val KEY_BEEPS = "beeps_enabled"
    private const val KEY_LAST_ROLE = "last_role"

    const val MIN_GAIN = 0.25f
    const val MAX_GAIN = 4.0f

    private lateinit var prefs: SharedPreferences

    private val _talkMode = MutableStateFlow(TalkMode.TOGGLE)
    val talkMode: StateFlow<TalkMode> = _talkMode.asStateFlow()

    private val _outputGain = MutableStateFlow(1.5f)
    val outputGain: StateFlow<Float> = _outputGain.asStateFlow()

    private val _micGain = MutableStateFlow(1.0f)
    val micGain: StateFlow<Float> = _micGain.asStateFlow()

    private val _overlayEnabled = MutableStateFlow(true)
    val overlayEnabled: StateFlow<Boolean> = _overlayEnabled.asStateFlow()

    private val _beepsEnabled = MutableStateFlow(true)
    val beepsEnabled: StateFlow<Boolean> = _beepsEnabled.asStateFlow()

    private val _peerAddress = MutableStateFlow<String?>(null)
    val peerAddress: StateFlow<String?> = _peerAddress.asStateFlow()

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _talkMode.value = runCatching {
            TalkMode.valueOf(prefs.getString(KEY_TALK_MODE, TalkMode.TOGGLE.name)!!)
        }.getOrDefault(TalkMode.TOGGLE)
        _outputGain.value = prefs.getFloat(KEY_OUTPUT_GAIN, 1.5f).coerceIn(MIN_GAIN, MAX_GAIN)
        _micGain.value = prefs.getFloat(KEY_MIC_GAIN, 1.0f).coerceIn(MIN_GAIN, MAX_GAIN)
        _overlayEnabled.value = prefs.getBoolean(KEY_OVERLAY_ENABLED, true)
        _beepsEnabled.value = prefs.getBoolean(KEY_BEEPS, true)
        _peerAddress.value = prefs.getString(KEY_PEER_ADDRESS, null)
    }

    fun setTalkMode(mode: TalkMode) {
        _talkMode.value = mode
        prefs.edit().putString(KEY_TALK_MODE, mode.name).apply()
    }

    fun setOutputGain(gain: Float) {
        val g = gain.coerceIn(MIN_GAIN, MAX_GAIN)
        _outputGain.value = g
        prefs.edit().putFloat(KEY_OUTPUT_GAIN, g).apply()
    }

    fun setMicGain(gain: Float) {
        val g = gain.coerceIn(MIN_GAIN, MAX_GAIN)
        _micGain.value = g
        prefs.edit().putFloat(KEY_MIC_GAIN, g).apply()
    }

    fun setOverlayEnabled(enabled: Boolean) {
        _overlayEnabled.value = enabled
        prefs.edit().putBoolean(KEY_OVERLAY_ENABLED, enabled).apply()
    }

    fun setBeepsEnabled(enabled: Boolean) {
        _beepsEnabled.value = enabled
        prefs.edit().putBoolean(KEY_BEEPS, enabled).apply()
    }

    fun setPeerAddress(address: String?) {
        _peerAddress.value = address
        prefs.edit().putString(KEY_PEER_ADDRESS, address).apply()
    }

    /** Última função ativa, usada para retomar após o sistema reiniciar o serviço. */
    var lastRole: Role
        get() = runCatching { Role.valueOf(prefs.getString(KEY_LAST_ROLE, Role.NONE.name)!!) }
            .getOrDefault(Role.NONE)
        set(value) {
            prefs.edit().putString(KEY_LAST_ROLE, value.name).apply()
        }

    fun overlayPosition(defaultX: Int, defaultY: Int): Pair<Int, Int> =
        prefs.getInt(KEY_OVERLAY_X, defaultX) to prefs.getInt(KEY_OVERLAY_Y, defaultY)

    fun saveOverlayPosition(x: Int, y: Int) {
        prefs.edit().putInt(KEY_OVERLAY_X, x).putInt(KEY_OVERLAY_Y, y).apply()
    }
}
