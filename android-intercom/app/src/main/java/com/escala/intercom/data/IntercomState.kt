package com.escala.intercom.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Estado do link RFCOMM com o outro celular. */
enum class LinkState {
    /** Nada em andamento. */
    IDLE,

    /** Host aguardando o cliente em accept(). */
    LISTENING,

    /** Cliente tentando conectar pela primeira vez. */
    CONNECTING,

    /** Link de dados ativo com o outro celular. */
    CONNECTED,

    /** Link caiu e está sendo restabelecido automaticamente. */
    RECONNECTING
}

enum class Role { NONE, HOST, CLIENT }

/** Para onde o áudio de comunicação está indo no momento. */
enum class AudioRoute { NONE, HELMET_BLUETOOTH, PHONE_FALLBACK }

data class IntercomUiState(
    val serviceRunning: Boolean = false,
    val role: Role = Role.NONE,
    val linkState: LinkState = LinkState.IDLE,
    val peerName: String? = null,
    val transmitting: Boolean = false,
    val peerTransmitting: Boolean = false,
    val audioRoute: AudioRoute = AudioRoute.NONE,
    val helmetName: String? = null,
    val overlayVisible: Boolean = false,
    val lastError: String? = null
) {
    val isConnected: Boolean get() = linkState == LinkState.CONNECTED
}

/**
 * Fonte única de verdade, compartilhada entre o serviço (que escreve),
 * a interface Compose e o botão flutuante (que observam).
 */
object IntercomStateHolder {
    private val _state = MutableStateFlow(IntercomUiState())
    val state: StateFlow<IntercomUiState> = _state.asStateFlow()

    fun update(transform: (IntercomUiState) -> IntercomUiState) {
        _state.update(transform)
    }

    fun reset() {
        _state.value = IntercomUiState()
    }
}
