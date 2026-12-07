# Intercom Capacete (Android)

Intercomunicador de voz **celular ↔ celular** via Bluetooth Classic (RFCOMM/SPP), com o áudio
roteado para o fone/intercomunicador Bluetooth do capacete (HFP/SCO) e um botão flutuante
sobre o Google Maps/Waze.

- Kotlin · minSdk 26 · targetSdk 35 · Jetpack Compose
- Áudio: PCM 16-bit, 16 kHz, mono, quadros de 20 ms (≈256 kbit/s), AEC + NS nativos, passa-altas de 150 Hz contra vento
- Protocolo: quadros `[0xA5][tipo][tamanho:2][payload]` com heartbeat e reconexão automática

## Estrutura

```
android-intercom/
├── build.gradle.kts / settings.gradle.kts / gradle.properties / gradlew
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/escala/intercom/
        │   ├── IntercomApp.kt              ← canal de notificação, init das preferências
        │   ├── MainActivity.kt             ← host do Compose
        │   ├── data/IntercomState.kt       ← StateFlow global (link, rota, transmitindo…)
        │   ├── data/IntercomSettings.kt    ← preferências (modo, ganhos, overlay, último par)
        │   ├── bluetooth/BluetoothLinkManager.kt ← Host/Cliente RFCOMM, protocolo, reconexão
        │   ├── audio/HelmetAudioRouter.kt  ← MODE_IN_COMMUNICATION + setCommunicationDevice / SCO
        │   ├── audio/AudioEngine.kt        ← AudioRecord/AudioTrack, AEC/NS, jitter buffer, mixagem dos bipes
        │   ├── audio/ToneSynth.kt          ← bipes de confirmação sintetizados
        │   ├── overlay/OverlayController.kt← WindowManager, arraste, encaixe nas bordas, Toggle/PTT
        │   ├── overlay/FloatingButtonView.kt ← botão de 76 dp (cinza / verde / vermelho)
        │   ├── service/IntercomService.kt  ← ForegroundService (microphone|connectedDevice), orquestração
        │   └── ui/ (MainScreen.kt, Permissions.kt, theme/Theme.kt)
        └── res/ (strings, temas, ícones vetoriais)
```

## Como usar

1. Pareie os dois celulares nas configurações de Bluetooth do sistema e conecte o capacete em cada um.
2. Abra o app nos dois e conceda as permissões (microfone, Bluetooth, notificações, sobreposição).
3. No celular A toque em **Modo Host**. No celular B selecione o celular A na lista e toque em **Conectar**.
4. Três bipes ascendentes no capacete indicam que o link está ativo. Toque no botão flutuante para falar
   (dois bipes ascendentes) e de novo para mutar (dois descendentes), ou use o modo **Push-to-Talk**.

## Observações de campo

- O bipe grave e longo indica link perdido. O cliente reconecta sozinho, com backoff de até 5 s,
  e o Host volta a aguardar. O SCO fica aberto por 30 s para evitar cliques na reconexão.
- Enquanto o link estiver conectado o microfone fica aberto (o indicador de privacidade aparece),
  mas o áudio só é enviado quando o botão está vermelho.
- Se o capacete não aparecer como dispositivo de comunicação, o app avisa "usando o celular" e
  oferece "Tentar rotear para o capacete de novo".
- Para viagens longas, tire o app da otimização de bateria (Configurações → Bateria).
