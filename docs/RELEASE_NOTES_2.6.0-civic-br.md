# OpenDroidAuto `2.6.0-civic-br` — Edição Honda Civic EXR 2015/2016 Brasil

Esta release é uma adaptação dedicada para o **Honda Civic EXR 2.0 2015/2016 Brasil** (9ª Geração Facelift com central multimídia **Honda Connect 7" / Fujitsu Ten Display Audio**, SoC Nvidia Tegra 3 T30 `armeabi-v7a`, Android 4.0.4 ICS API 15), construída sobre a base da versão **[2.6.0](https://github.com/MaKi983/OpenDroidAuto/releases/tag/2.6.0)** do projeto original **OpenDroidAuto** por **Mike ([MaKi983](https://github.com/MaKi983))**.

---

## ✨ O que há de novo na adaptação `2.6.0-civic-br`

### 🔊 Áudio, Foco Nativo (`Honda ModeMgr`) & Adaptador Sem Fio (Wireless Dongle)
- **Inicialização direta no canal `197` (Áudio + Vídeo Bluetooth):** evita tela preta e áudio mudo ao abrir o Android Auto, confirmando `CompDisp` e desmutando o DSP/amplificador sem bloquear a *main thread*.
- **Sincronização de *Cold Boot* (`OpeningScreen` / `ModeMgr`):** detecta quando a central ainda está executando a abertura da Honda e aguarda a conclusão do *resume* nativo antes de iniciar a projeção, eliminando conflitos com `BtaTopActivity`/`TunerActivity` na partida do carro.
- **Autoverificação de foco e limpeza de callbacks órfãos:** revalida automaticamente o canal `197` após o início da sessão e remove `BinderProxy` órfãos no `ModeMgrService` (`DeadObjectException`).
- **Isolamento de Rádio FM/AM e Debounce de Bluetooth:**
  - Mantém o foco de áudio durante pausas/fala do assistente (`MediaAudioOutput.suspend()`), impedindo vazamento do rádio FM nativo enquanto o Google Assistente / Gemini responde.
  - Pausa automaticamente a mídia (`Spotify` / `YouTube Music`) ao trocar para fontes físicas do painel (`FM`, `AM`, `CD`) ou desligar o som, retomando a reprodução automaticamente ao voltar para o Bluetooth (`197`).
  - Debounce inteligente de `1.8s` para transientes de reconexão Bluetooth (`255`) e fila de áudio expandida para `64` buffers em `AudioCodec`, absorvendo *jitter* de adaptadores Android Auto sem fio (Wi-Fi Dongle USB).

### 🎙️ Microfone, Tecla `TALK` & Google Assistente / Gemini
- **Interceptação limpa da tecla física `TALK` do volante (`-65526`):** suprime o sequestro de tela pelo `VoiceTag` nativo da Honda e libera automaticamente o canal `133` caso acionado, mantendo o Google Assistente / Gemini na tela de 7".
- **Roteamento seguro de microfone ALSA Tegra 3:** solicita foco estritamente no índice `197` e garante liberação determinística do descritor `AudioRecord`, prevenindo erros de hardware `NvAudioALSA: err -16 EBUSY`.
- **Encerramento limpo de sessão:** impede requisições residuais ao canal `133` durante o desligamento do serviço (`ODAService.stop()`).

### 🎛️ Comandos de Volante & Painel Superior `I-MID`
- **Captura sob demanda:** os comandos do volante são capturados apenas quando o Android Auto está ativo em primeiro plano e devolvidos imediatamente ao sistema original do carro ao ir para segundo plano.
- **Tecla `SOURCE` (`-65531`):** configurável entre *Play/Pause instantâneo* (`TOGGLE_PLAY`, padrão) ou *Troca nativa de fonte de áudio do carro* (`CHANGE_AUDIO_SOURCE`).
- **Proteção total do painel `I-MID` (Civic 2015/2016 Brasil):** mantém `setImidConnectStatus(0)` de forma incondicional, preservando odômetro, computador de bordo, câmera **LaneWatch** e informações nativas sem tela preta.

### 📱 Widget Nativo Honda Connect & Decodificação por Hardware Tegra 3
- **Widget dinâmico 2x2 estilo Honda Connect:** visual calibrado no padrão índigo translúcido original da central Fujitsu Ten com indicador dinâmico de status e opção nas configurações para habilitar/desabilitar auto-start via USB.
- **Vídeo H.264 por Hardware (`OpenMAX IL`):** compilado com otimizações `-O3` e R8/ProGuard, superfície transparente sem oclusão de framebuffer e validação prévia de dimensões/superfície `ANativeWindow` no boot.

---

## 📦 Arquivos desta Release

| Arquivo | Descrição |
| :--- | :--- |
| **`HondaAppCenter_A1.apk`** | APK pronto para instalação direta via pendrive na central Honda Connect (mantém o nome de pacote/arquivo da whitelist de pré-instalação). |
| **`OpenDroidAuto-2.6.0-civic-br-HondaAppCenter_A1.zip`** | Pacote completo contendo `HondaAppCenter_A1.apk`, guia rápido `LEIA-ME-INSTALACAO.txt` e hashes `SHA256SUMS.txt`. |
| **`LEIA-ME-INSTALACAO.txt`** | Passo a passo resumido para instalação via pendrive USB FAT32 no carro. |
| **`SHA256SUMS.txt`** | Assinaturas SHA-256 para conferência de integridade dos arquivos baixados. |

---

## 🚗 Como Instalar no Honda Civic EXR 2015/2016 Brasil

1. Formate um pendrive em **FAT32**.
2. Copie o arquivo **`HondaAppCenter_A1.apk`** para a raiz do pendrive.
3. Conecte o pendrive na porta USB do console central do Civic.
4. Na central Honda Connect, abra o instalador de aplicativos (ex.: *Honda Permissions / App Installer*) e instale o `HondaAppCenter_A1.apk`.
5. Conecte o smartphone via cabo USB (ou conecte o adaptador Wireless Android Auto USB) para iniciar automaticamente.

> **Nota sobre atualização sobre versões anteriores:** caso você já tenha uma versão instalada assinada por outra chave (como a build oficial do MaKi983), desinstale a versão anterior do OpenDroidAuto antes de instalar esta edição pela primeira vez.

---

## 🙏 Créditos

- Baseado no **[OpenDroidAuto 2.6.0](https://github.com/MaKi983/OpenDroidAuto)** desenvolvido por **Mike ([MaKi983](https://github.com/MaKi983))** e contribuidores do projeto `aasdk` / `OpenDroidAuto`.
- Adaptação, engenharia reversa de integração `ModeMgr`/`StateMgr`/`I-MID` e calibração automotiva para o **Honda Civic EXR 2016 Brasil** por **Everton Vieira ([@vieiraEverton](https://github.com/vieiraEverton))**.
