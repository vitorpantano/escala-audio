package com.escala.intercom.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.escala.intercom.data.AudioRoute
import com.escala.intercom.data.IntercomSettings
import com.escala.intercom.data.IntercomStateHolder
import com.escala.intercom.data.IntercomUiState
import com.escala.intercom.data.LinkState
import com.escala.intercom.data.Role
import com.escala.intercom.data.TalkMode
import com.escala.intercom.service.IntercomService
import com.escala.intercom.ui.theme.IntercomGreen
import com.escala.intercom.ui.theme.IntercomGrey
import com.escala.intercom.ui.theme.IntercomOrange
import com.escala.intercom.ui.theme.IntercomRed
import kotlin.math.roundToInt

data class PairedDevice(val name: String, val address: String, val kind: String, val isPhone: Boolean)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen() {
    val context = LocalContext.current
    val state by IntercomStateHolder.state.collectAsStateWithLifecycle()
    val talkMode by IntercomSettings.talkMode.collectAsStateWithLifecycle()
    val outputGain by IntercomSettings.outputGain.collectAsStateWithLifecycle()
    val micGain by IntercomSettings.micGain.collectAsStateWithLifecycle()
    val overlayEnabled by IntercomSettings.overlayEnabled.collectAsStateWithLifecycle()
    val beepsEnabled by IntercomSettings.beepsEnabled.collectAsStateWithLifecycle()
    val savedPeer by IntercomSettings.peerAddress.collectAsStateWithLifecycle()

    var missing by remember { mutableStateOf(Permissions.missing(context)) }
    var canOverlay by remember { mutableStateOf(Permissions.canDrawOverlays(context)) }
    var btEnabled by remember { mutableStateOf(isBluetoothEnabled(context)) }
    var devices by remember { mutableStateOf(loadPairedDevices(context)) }
    var selected by remember { mutableStateOf(savedPeer) }

    fun refresh() {
        missing = Permissions.missing(context)
        canOverlay = Permissions.canDrawOverlays(context)
        btEnabled = isBluetoothEnabled(context)
        devices = loadPairedDevices(context)
        if (selected == null) selected = savedPeer
        // Permissão de sobreposição concedida com o serviço rodando: exibe o botão agora.
        if (canOverlay && IntercomSettings.overlayEnabled.value && IntercomStateHolder.state.value.serviceRunning &&
            !IntercomStateHolder.state.value.overlayVisible
        ) {
            IntercomService.send(context, IntercomService.ACTION_REFRESH_OVERLAY)
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refresh() }
    val enableBtLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { refresh() }

    val ready = missing.isEmpty() && btEnabled

    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Intercom Capacete",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Celular ↔ celular via Bluetooth, áudio no fone do capacete",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // ---------------------------------------------------------- Permissões
            if (missing.isNotEmpty() || !canOverlay || !btEnabled) {
                item {
                    SectionCard("Permissões necessárias", highlight = true) {
                        if (missing.isNotEmpty()) {
                            Text("Faltando: " + missing.joinToString { Permissions.label(it) })
                            Spacer(Modifier.height(8.dp))
                            Button(
                                onClick = { permissionLauncher.launch(Permissions.runtimePermissions()) },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Conceder permissões") }
                            TextButton(onClick = { openAppSettings(context) }) {
                                Text("Abrir configurações do app (se negadas permanentemente)")
                            }
                        }
                        if (!canOverlay) {
                            Spacer(Modifier.height(8.dp))
                            Text("O botão flutuante sobre o Maps/Waze precisa de \"Sobrepor a outros apps\".")
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = { openOverlaySettings(context) },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Permitir sobreposição") }
                        }
                        if (missing.isEmpty() && !btEnabled) {
                            Spacer(Modifier.height(8.dp))
                            Text("O Bluetooth está desligado.")
                            Spacer(Modifier.height(8.dp))
                            Button(
                                onClick = {
                                    @SuppressLint("MissingPermission")
                                    val i = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                                    runCatching { enableBtLauncher.launch(i) }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Ligar Bluetooth") }
                        }
                    }
                }
            }

            // ---------------------------------------------------------- Status + botão de fala
            item {
                StatusCard(
                    state = state,
                    talkMode = talkMode,
                    onToggle = { IntercomService.send(context, IntercomService.ACTION_TOGGLE_TALK) },
                    onPtt = { pressed ->
                        IntercomService.send(context, IntercomService.ACTION_SET_TALK) {
                            putExtra(IntercomService.EXTRA_TALK, pressed)
                        }
                    },
                    onReroute = { IntercomService.send(context, IntercomService.ACTION_REROUTE) }
                )
            }

            // ---------------------------------------------------------- Conexão
            item {
                SectionCard("Conexão") {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { IntercomService.startHost(context) },
                            enabled = ready,
                            modifier = Modifier
                                .weight(1f)
                                .height(56.dp)
                        ) { Text("Modo Host\n(aguardar)", textAlign = TextAlign.Center) }
                        Button(
                            onClick = { selected?.let { IntercomService.connect(context, it) } },
                            enabled = ready && selected != null,
                            colors = ButtonDefaults.buttonColors(containerColor = IntercomGreen),
                            modifier = Modifier
                                .weight(1f)
                                .height(56.dp)
                        ) { Text("Conectar ao\nselecionado", textAlign = TextAlign.Center) }
                    }
                    Text(
                        "Um celular fica em Host e o outro escolhe o Host na lista abaixo e toca em Conectar.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                    if (state.serviceRunning) {
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (state.role != Role.NONE) {
                                OutlinedButton(
                                    onClick = { IntercomService.send(context, IntercomService.ACTION_DISCONNECT) },
                                    modifier = Modifier.weight(1f)
                                ) { Text("Desconectar") }
                            }
                            OutlinedButton(
                                onClick = { IntercomService.send(context, IntercomService.ACTION_STOP) },
                                modifier = Modifier.weight(1f)
                            ) { Text("Encerrar serviço", color = IntercomRed) }
                        }
                    }
                }
            }

            // ---------------------------------------------------------- Aparelhos pareados
            item {
                SectionCard("Celular pareado (outro motociclista)") {
                    if (!Permissions.hasBluetoothConnect(context)) {
                        Text("Conceda a permissão de Bluetooth para listar os aparelhos.")
                    } else if (devices.isEmpty()) {
                        Text("Nenhum aparelho pareado. Pareie os dois celulares nas configurações de Bluetooth.")
                    }
                    devices.forEach { dev ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { selected = dev.address }
                                .padding(vertical = 6.dp)
                        ) {
                            RadioButton(selected = selected == dev.address, onClick = { selected = dev.address })
                            Column(Modifier.weight(1f)) {
                                Text(dev.name, fontWeight = if (dev.isPhone) FontWeight.Bold else FontWeight.Normal)
                                Text(
                                    "${dev.kind} · ${dev.address}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    Row {
                        TextButton(onClick = { refresh() }) { Text("Atualizar lista") }
                        TextButton(onClick = {
                            context.startActivity(
                                Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }) { Text("Parear novo") }
                    }
                }
            }

            // ---------------------------------------------------------- Botão flutuante e modo
            item {
                SectionCard("Botão flutuante e modo de fala") {
                    SwitchRow(
                        title = "Mostrar botão flutuante",
                        subtitle = if (canOverlay) "Fica sobre o Maps/Waze enquanto o serviço roda"
                        else "Requer permissão de sobreposição",
                        checked = overlayEnabled && canOverlay,
                        onChange = { on ->
                            if (on && !canOverlay) openOverlaySettings(context)
                            IntercomSettings.setOverlayEnabled(on)
                        }
                    )
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Text("Modo de fala", fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = talkMode == TalkMode.TOGGLE,
                            onClick = { IntercomSettings.setTalkMode(TalkMode.TOGGLE) },
                            shape = SegmentedButtonDefaults.itemShape(0, 2)
                        ) { Text("Toggle (toque)") }
                        SegmentedButton(
                            selected = talkMode == TalkMode.PUSH_TO_TALK,
                            onClick = { IntercomSettings.setTalkMode(TalkMode.PUSH_TO_TALK) },
                            shape = SegmentedButtonDefaults.itemShape(1, 2)
                        ) { Text("Push-to-Talk") }
                    }
                    Text(
                        if (talkMode == TalkMode.TOGGLE) "Um toque liga, outro toque desliga a transmissão."
                        else "Segure o botão enquanto fala; solte para mutar.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    SwitchRow(
                        title = "Bipes de confirmação",
                        subtitle = "Sinal no capacete ao ligar/desligar e ao conectar",
                        checked = beepsEnabled,
                        onChange = { IntercomSettings.setBeepsEnabled(it) }
                    )
                }
            }

            // ---------------------------------------------------------- Áudio
            item {
                SectionCard("Áudio") {
                    GainSlider(
                        title = "Volume de saída (voz recebida)",
                        value = outputGain,
                        onChange = { IntercomSettings.setOutputGain(it) }
                    )
                    GainSlider(
                        title = "Ganho do microfone",
                        value = micGain,
                        onChange = { IntercomSettings.setMicGain(it) }
                    )
                    Text(
                        "PCM 16-bit · 16 kHz · mono (≈256 kbit/s). Cancelamento de eco e supressão de ruído nativos ativados.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

// ============================================================== Componentes

@Composable
private fun StatusCard(
    state: IntercomUiState,
    talkMode: TalkMode,
    onToggle: () -> Unit,
    onPtt: (Boolean) -> Unit,
    onReroute: () -> Unit
) {
    val (color, label) = when {
        !state.serviceRunning || state.linkState == LinkState.IDLE -> IntercomGrey to "Desconectado"
        state.linkState == LinkState.LISTENING -> IntercomGrey to "Aguardando o outro celular…"
        state.linkState == LinkState.CONNECTING -> IntercomGrey to "Conectando a ${state.peerName ?: "…"}"
        state.linkState == LinkState.RECONNECTING -> IntercomOrange to "Sinal perdido, reconectando…"
        state.transmitting -> IntercomRed to "TRANSMITINDO"
        else -> IntercomGreen to "Conectado · microfone mudo"
    }

    SectionCard("Status") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val talkModifier = if (state.isConnected) {
                if (talkMode == TalkMode.TOGGLE) {
                    Modifier.clickable { onToggle() }
                } else {
                    Modifier.pointerInput(Unit) {
                        detectTapGestures(onPress = {
                            onPtt(true)
                            tryAwaitRelease()
                            onPtt(false)
                        })
                    }
                }
            } else Modifier

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(96.dp)
                    .clip(CircleShape)
                    .background(color)
                    .border(4.dp, if (state.peerTransmitting) Color.White else Color.Transparent, CircleShape)
                    .then(talkModifier)
            ) {
                Text(
                    when {
                        !state.isConnected -> "OFF"
                        state.transmitting -> "AO\nVIVO"
                        talkMode == TalkMode.PUSH_TO_TALK -> "SEGURE"
                        else -> "TOQUE"
                    },
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    fontSize = 15.sp
                )
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(label, fontWeight = FontWeight.Bold, color = color, fontSize = 18.sp)
                state.peerName?.let { Text("Par: $it") }
                Text(
                    when (state.role) {
                        Role.HOST -> "Função: Host"
                        Role.CLIENT -> "Função: Cliente"
                        Role.NONE -> "Função: —"
                    }
                )
                Text(
                    when (state.audioRoute) {
                        AudioRoute.HELMET_BLUETOOTH -> "Capacete: ${state.helmetName ?: "conectado"}"
                        AudioRoute.PHONE_FALLBACK -> "Capacete não detectado (usando o celular)"
                        AudioRoute.NONE -> "Áudio inativo"
                    },
                    color = if (state.audioRoute == AudioRoute.PHONE_FALLBACK) IntercomOrange
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (state.peerTransmitting) Text("O outro está falando", color = IntercomGreen)
            }
        }
        if (state.audioRoute == AudioRoute.PHONE_FALLBACK) {
            TextButton(onClick = onReroute) { Text("Tentar rotear para o capacete de novo") }
        }
        state.lastError?.let {
            Spacer(Modifier.height(6.dp))
            Text(it, color = IntercomRed, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun SectionCard(title: String, highlight: Boolean = false, content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (highlight) Color(0xFF3A2A14) else MaterialTheme.colorScheme.surface
        ),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun GainSlider(title: String, value: Float, onChange: (Float) -> Unit) {
    Column(Modifier.padding(bottom = 8.dp)) {
        Row {
            Text(title, modifier = Modifier.weight(1f))
            Text("${(value * 100).roundToInt()}%", fontWeight = FontWeight.Bold)
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = IntercomSettings.MIN_GAIN..IntercomSettings.MAX_GAIN
        )
    }
}

// ============================================================== Utilitários

private fun isBluetoothEnabled(context: Context): Boolean =
    runCatching {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
    }.getOrDefault(false)

@SuppressLint("MissingPermission")
private fun loadPairedDevices(context: Context): List<PairedDevice> {
    if (!Permissions.hasBluetoothConnect(context)) return emptyList()
    val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
    return runCatching {
        adapter.bondedDevices.orEmpty().map { d ->
            val major = d.bluetoothClass?.majorDeviceClass
            val (kind, isPhone) = when (major) {
                BluetoothClass.Device.Major.PHONE -> "Celular" to true
                BluetoothClass.Device.Major.AUDIO_VIDEO -> "Fone/Áudio" to false
                BluetoothClass.Device.Major.COMPUTER -> "Computador" to false
                else -> "Outro" to false
            }
            PairedDevice(d.name ?: d.address, d.address, kind, isPhone)
        }.sortedWith(compareByDescending<PairedDevice> { it.isPhone }.thenBy { it.name.lowercase() })
    }.getOrDefault(emptyList())
}

private fun openOverlaySettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}

private fun openAppSettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}
