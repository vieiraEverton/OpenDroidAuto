# OpenDroidAuto — Edição Honda Civic EXR 2015/2016 Brasil 🇧🇷

Receptor **Android Auto** nativo para a central multimídia **Honda Connect 7" (Fujitsu Ten Display Audio)** do **Honda Civic EXR 2.0 2015/2016 Brasil** (SoC Nvidia Tegra 3 `armeabi-v7a`, Android 4.0.4 ICS API 15).

Versão atual: **`2.6.0-civic-br`** *(baseada na versão [2.6.0](https://github.com/MaKi983/OpenDroidAuto/releases/tag/2.6.0) de Mike / [MaKi983](https://github.com/MaKi983))*.

📥 **Download direto para instalação via pendrive:** acesse a aba [**Releases**](https://github.com/vieiraEverton/OpenDroidAuto/releases) e baixe o arquivo `HondaAppCenter_A1.apk`.

---

## 🚗 Principais Adaptações para o Civic Brasileiro

- **Integração Nativa com `Honda ModeMgr` & `StateMgr`:**
  - Inicialização direta no canal `197` (Áudio + Vídeo Bluetooth) sem bloquear a *main thread* e sem áudio mudo na partida.
  - Sincronização inteligente em partida a frio (*Cold Boot*), aguardando o término da `OpeningScreen` e do *resume* nativo da central antes de abrir a projeção.
  - Isolamento de áudio durante interações de voz (impede que o rádio FM/AM vaze nos alto-falantes enquanto o Google Assistente / Gemini fala).
  - Pausa automática da mídia ao alternar para fontes físicas do painel (`FM`, `AM`, `CD`) e retomada automática ao retornar para o Bluetooth, com debounce de `1.8s` otimizado para adaptadores **Wireless Android Auto (Dongle Wi-Fi USB)** e fila resiliente de `64` buffers.
- **Comandos de Volante & Assistente de Voz (Gemini / Google Assistente):**
  - Captura das teclas do volante estritamente quando o Android Auto está aberto, devolvendo o controle ao carro em segundo plano.
  - Tecla **`TALK`** do volante dedicada ao Google Assistente / Gemini (suprimindo o `VoiceTag` nativo da Honda e prevenindo travamentos ALSA `EBUSY` no Tegra 3).
  - Tecla **`SOURCE`** configurável entre *Play/Pause* instantâneo (padrão) ou troca nativa de fonte de áudio do veículo.
- **Preservação Integral do Painel `I-MID` & Câmeras:**
  - Mantém `setImidConnectStatus(0)` incondicionalmente para preservar computador de bordo, odômetro, metadados nativos, câmera de ré e **LaneWatch** sem tela preta.
- **Widget 2x2 Honda Connect & Vídeo por Hardware (`OpenMAX IL`):**
  - Widget dinâmico 2x2 com estética índigo translúcida nativa do Honda Connect e opção de *auto-start* ao conectar USB.
  - Decodificação H.264 acelerada por hardware no Nvidia Tegra 3 com superfície validada antes da abertura do decoder.

---

## 💾 Instalação na Central Multimídia

1. Formate um pendrive em **FAT32**.
2. Copie o arquivo **`HondaAppCenter_A1.apk`** (disponível em [Releases](https://github.com/vieiraEverton/OpenDroidAuto/releases)) para a raiz do pendrive.
3. Conecte o pendrive na porta USB do console central do Civic e instale o `HondaAppCenter_A1.apk` pelo instalador da central.
4. Conecte seu smartphone via cabo USB ou utilize um **adaptador sem fio de Android Auto (dongle USB)** na porta USB da central.

---

## 🛠️ Compilação Local (Build)

Requer **JDK 17**, Android SDK Platform 34 e **Android NDK r17c (`17.2.4988734`)**:

```sh
./gradlew testDebugUnitTest
./gradlew assembleRelease
```

O APK otimizado com R8/ProGuard e `-O3` será gerado em `app/build/outputs/apk/release/HondaAppCenter_A1.apk`.

Para assinar com uma keystore própria de release, defina as variáveis de ambiente (ou Secrets no GitHub Actions):

```text
ODA_RELEASE_STORE_FILE
ODA_RELEASE_STORE_PASSWORD
ODA_RELEASE_KEY_ALIAS
ODA_RELEASE_KEY_PASSWORD
```

---

## 📜 Créditos e Licença

- Projeto base: **[MaKi983/OpenDroidAuto](https://github.com/MaKi983/OpenDroidAuto)** (v2.6.0).
- Adaptação para Honda Civic EXR 2015/2016 Brasil: **[@vieiraEverton](https://github.com/vieiraEverton)**.
- Distribuído sob licença **GPL-3.0**. Veja [LICENSE](LICENSE).
