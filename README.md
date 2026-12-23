# CameraSRT

App Android que envia o vídeo de uma placa de captura USB (UVC) para o OBS, por SRT.
1080p 30 fps, latência de 1500 ms, áudio opcional, H.264 ou H.265.

## Baixar o APK

1. Abra a aba **Actions** deste repositório e toque na execução mais recente de "Gerar APK".
2. Em **Artifacts**, baixe `CameraSRT-apk` (é preciso estar logado no GitHub).
3. Descompacte e instale o `CameraSRT.apk` (permita instalar de fontes desconhecidas).

## OBS

1. Fontes > + > Fonte de mídia.
2. Desmarque "Arquivo local".
3. Entrada: `srt://0.0.0.0:9000?mode=listener&latency=1500000` (latência em microssegundos)
4. Formato de entrada: `mpegts`
5. Libere a porta 9000 UDP no firewall do computador.

## No celular

Informe o IP do computador, a porta 9000 e toque em "Transmitir".
Mantenha o app aberto na tela durante a transmissão.
Sem permissão de câmera o Android não libera a placa; o microfone só é necessário para o áudio.

## Diagnóstico

Com a placa conectada, toque em "Diagnóstico da placa" e depois em "Copiar".
O relatório mostra formatos, resoluções, fps, versão USB e áudio da placa.

## Rede

Use Wi-Fi de 5 GHz ou cabo (adaptador). Se o celular só tiver uma porta USB, use um hub
USB-C com carregamento (PD) para ligar a placa e o carregador ao mesmo tempo.
