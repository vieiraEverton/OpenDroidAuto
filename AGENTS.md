# Diretrizes de Engenharia e Otimização Extrema — OpenDroidAuto (Honda Civic EXR 2016 Brasil)

Este documento define as regras **obrigatórias** de arquitetura, desempenho extremo, concorrência nativa/JNI e integração automotiva para qualquer agente de IA operando no repositório **OpenDroidAuto**.

---

## ⚡ 1. Mandato de Otimização Extrema (Hardware Limitado — Regra Inegociável)

A central multimídia **Honda Connect (Fujitsu Ten Display Audio)** possui recursos severamente restritos:
- **SoC:** Nvidia Tegra 3 (T30) Quad-Core ARM Cortex-A9 @ 1.2 GHz (32-bit `armeabi-v7a`, ~1790 BogoMIPS, arquitetura de 2012 com modelo de memória fraco ARMv7).
- **Sistema & Runtime:** Android 4.0.4 (Ice Cream Sandwich, API 15) rodando **Dalvik VM** (sem ART, coletor de lixo *stop-the-world* com pausas de `17–45 ms`).
- **Memória:** `982 MB` de RAM total (~`17 MB` livres em operação normal) e limite estrito de **`dalvik.vm.heapgrowthlimit = 48m`** por processo.
- **Barramento USB Compartilhado:** As portas USB do carro compartilham o mesmo controlador Host USB 2.0 (`Bus 001`) com o adaptador sem fio Android Auto (Wi-Fi dongle) e pendrives.

**Todo código e APK gerado DEVE ser extremamente otimizado por padrão, sem que o usuário precise lembrar:**

1. **Zero Alocação em Hot Paths (Anti-GC Dalvik):**
   - Nunca aloque objetos temporários (`new Handler()`, `byte[]`, wrappers, coleções ou concatenação de strings fora de `if (Log.isDebug())`) nos fluxos contínuos de vídeo ([`OMXVideoOutput.write`](file:///home/everton/Projects/Everton/OpenDroidAuto/app/src/main/java/it/smg/hu/projection/OMXVideoOutput.java)), áudio (`AudioCodec`), touch ([`InputDevice.onTouch`](file:///home/everton/Projects/Everton/OpenDroidAuto/app/src/main/java/it/smg/hu/projection/InputDevice.java)) ou teclas. Reutilize instâncias estáticas/finais.
2. **Proibido Dormir ou Bloquear na Main UI Thread:**
   - **NUNCA** invoque `Thread.sleep()`, `SystemClock.sleep()` ou `CountDownLatch.await()` / `waitForCond()` quando `Looper.myLooper() == Looper.getMainLooper()`.
   - Dormir na UI thread durante `onResume()` ou `onServiceConnected()` impede o `WindowManager` de realizar o layout e criar a `SurfaceView`, provocando deadlock de 3 segundos e tela preta permanente.
3. **Concorrência ARMv7 & Serialização C++ (`strand_`):**
   - Devido ao modelo de memória fraco do Cortex-A9, todo estado lido entre threads exige `volatile` / `AtomicBoolean` em Java e `std::atomic` (`memory_order_acquire`/`release`) em C++.
   - Chamadas JNI originadas da UI (como `releaseFocus` / `gainFocus` em [`VideoService.cpp`](file:///home/everton/Projects/Everton/OpenDroidAuto/aasdk/src/main/cpp/libaasdk-jni/service/VideoService.cpp)) devem despachar via `strand_->dispatch(...)` e nunca enviar mensagens criptografadas antes de `channelReady_ == true` (evitando `SSL_WRITE(2)` antes do fim do handshake TLS).
4. **Idempotência Estrita do Decoder de Hardware (`OMX.Nvidia.h264.decode`):**
   - Em [`OMXVideoOutput.java`](file:///home/everton/Projects/Everton/OpenDroidAuto/app/src/main/java/it/smg/hu/projection/OMXVideoOutput.java), `init()` e `stop()` devem ser serializados por `codecLock_` e rastrear `activeSurface_`. Se o decoder já estiver rodando na mesma `Surface` válida, `init()` deve retornar `true` em `0 ms` sem instanciar um segundo decoder (`-22 EINVAL` / leak de `ANativeWindow`).
   - As dimensões para `ANativeWindow` devem seguir estritamente `(width, height)`, e a `SurfaceView` de [`activity_player.xml`](file:///home/everton/Projects/Everton/OpenDroidAuto/app/src/main/res/layout/activity_player.xml) nunca deve ter `android:background="#000000"`.
5. **Economia de Threads, Activities e I/O:**
   - Nunca crie threads em `onResume()` sem *fast-path*, guarda `AtomicBoolean` *in-flight* e *cooldown* (como em [`ODALog.java`](file:///home/everton/Projects/Everton/OpenDroidAuto/app/src/main/java/it/smg/hu/config/ODALog.java)).
   - [`UsbActivity.java`](file:///home/everton/Projects/Everton/OpenDroidAuto/app/src/main/java/it/smg/hu/ui/UsbActivity.java) deve permanecer isolada (`taskAffinity=""`, `noHistory="true"`) e encerrar imediatamente em `onCreate()` com `overridePendingTransition(0, 0)`.
   - `STOP_ACTION` em [`PlayerActivity.java`](file:///home/everton/Projects/Everton/OpenDroidAuto/app/src/main/java/it/smg/hu/ui/PlayerActivity.java) deve ficar registrado de `onCreate()` até `onDestroy()` para impedir instâncias zumbis caso o `ModeMgr` abra o rádio antes do fim do `ODAService.stop()`.

---

## 🔊 2. Regras Automotivas Mandatórias (Honda ModeMgr, I-MID, Áudio e Teclas)

1. **Regra Inviolável do I-MID (Painel Superior de 5"):**
   - **NUNCA** chame `modeMgrManager_.setImidConnectStatus(1)`. No Civic EXR 2015/2016 Brasil isso deixa o I-MID em tela preta permanente. Mantenha sempre `modeMgrManager_.setImidConnectStatus(0)`.
2. **Índices Estáveis do `ModeMgr`:**
   - `modeMgrAudioVideoIdx()` = `197` (Áudio Bluetooth/AA + Vídeo).
   - `modeMgrVideoIdx()` = `133` (Apenas Vídeo — estável; **não** usar `214` com `sendModeMgrOnReqForceVideo`, pois o ModeMgr rejeita e expulsa para o `DA_Launcher`).
   - Quando `rcvOnInsCmd` conceder apenas o delta de vídeo (`modestate = 6`) porque `onAudioAddr` já era `197`, preserve `NOTIFY_AUDIO` em `currentModeState_` para não derrubar `hasAudioFocus_` falsamente.
3. **Microfone & Google Assistente / Gemini:**
   - Sempre requisitar foco de microfone no índice `197` (nunca em `133`, que corrompe o ALSA com `NvAudioALSA: err -16 EBUSY`).
   - Em [`AudioInput.java`](file:///home/everton/Projects/Everton/OpenDroidAuto/app/src/main/java/it/smg/hu/projection/AudioInput.java), sempre parar, liberar e anular `audioRecord_ = null` em qualquer saída ou exceção.
   - Em [`MediaAudioOutput.java`](file:///home/everton/Projects/Everton/OpenDroidAuto/app/src/main/java/it/smg/hu/projection/MediaAudioOutput.java), nunca liberar foco de áudio em `suspend()` (evita vazamento do rádio FM durante fala do assistente).
4. **Volante & Botão Capacitivo VOLTAR:**
   - Teclas do volante (`SOURCE = -65531`, `TALK = -65526`) só devem ser capturadas com o Android Auto em primeiro plano (`notifySteeringMenuDispMode(1)`) e devolvidas ao ir para background (`notifySteeringMenuDispMode(0)`).
   - **Botão VOLTAR da central (`KEYCODE_BACK = 4`):** controlado pela opção `conn_back_button_nav` (padrão `true` em Conectividade). Toque curto envia `ButtonCode.BACK (0x04)` ao Android Auto; segurar (`>= 500 ms`, detecção híbrida via `Handler` + `onKeyLongPress` para suportar teclas capacitivas do MCU sem `EV_REP`) encerra a sessão (`exitSession()`).

---

## 🛠️ 3. Ambiente de Compilação, Qualidade Release e Git

- **JDK 17 obrigatório:** `JAVA_HOME=/home/everton/.jdks/jdk-17.0.21+9` (Gradle 8.11 com Java 7 target falha no OpenJDK 25).
- **Android NDK r17c obrigatório:** `/home/everton/Android/Sdk/ndk/17.2.4988734` (`armeabi-v7a`, API 15).
- **Build & Testes:**
  ```bash
  JAVA_HOME=/home/everton/.jdks/jdk-17.0.21+9 ./gradlew testDebugUnitTest assembleRelease
  ```
  - Verificar que o APK final ([`app/build/outputs/apk/release/HondaAppCenter_A1.apk`](file:///home/everton/Projects/Everton/OpenDroidAuto/app/build/outputs/apk/release/HondaAppCenter_A1.apk), ~4.0–4.1 MB) foi gerado com R8/ProGuard, `NDK_DEBUG=0`, `-O3` e `NDK_OUT` isolado por variante.
- **Sincronização Obrigatória no GitHub:** Sempre que gerar ou atualizar um APK, faça `git commit` e `git push` mantendo `civic-exr-2016-brasil` e `main` sincronizadas em `git@github.com:vieiraEverton/OpenDroidAuto.git`.
