# CameraSRT

App Android que envia para o OBS, por SRT, o vídeo de uma placa de captura USB (UVC)
ou das câmeras do próprio celular. Resolução e fps conforme a fonte, áudio opcional,
H.264 ou H.265, latência escolhida no app e tally do OBS.

## Baixar o APK

1. Abra a aba **Actions** e toque na execução mais recente de "Gerar APK".
2. Em **Artifacts**, baixe `CameraSRT-apk` (é preciso estar logado no GitHub).
3. Descompacte e instale o `CameraSRT.apk` (permita instalar de fontes desconhecidas).

## OBS: fonte de vídeo

1. Fontes > + > Fonte de mídia.
2. Desmarque **Arquivo local**.
3. Entrada: `srt://0.0.0.0:9000?mode=listener`
4. Formato de entrada: `mpegts`
5. Desmarque **Reiniciar reprodução quando a fonte se tornar ativa**
   (senão a conexão cai cada vez que a cena vai para o programa).
6. Libere a porta 9000 **UDP** no firewall do computador.

Não coloque `latency=` na entrada: o SRT usa o maior valor entre os dois lados,
e assim a latência passa a ser a escolhida no app.

## OBS: tally (borda verde e vermelha)

1. Ferramentas > Configurações do servidor WebSocket > **Ativar servidor WebSocket**.
2. Em "Mostrar informações de conexão", copie a senha.
3. Libere a porta 4455 **TCP** no firewall.
4. No app, abra o menu, ligue "Borda verde/vermelha" e informe a senha.
   Se o app não achar a fonte sozinho, informe o nome dela.

- Verde, "PREVIEW": a fonte está na cena do preview (Modo Estúdio).
- Vermelho, "AO VIVO" piscando: a fonte está no programa.
- Sem borda, "TRANSMITINDO": enviando, mas fora do preview e do programa.

Com o tally desligado, a borda vermelha e o "AO VIVO" indicam que o app está transmitindo.

## No celular

Toque em ☰, informe o IP do computador e a porta, feche o menu e toque no botão REC.
Mantenha o app aberto na tela durante a transmissão.
Se a imagem falhar no Wi-Fi, aumente a latência no menu (500 ou 1500 ms).

## Câmeras, resolução e fps

No menu, em **Câmera**, escolha a placa de captura ou uma câmera do celular.
Em **Resolução e FPS** aparecem só os modos que a fonte e o codificador aceitam.

- A câmera pode ser trocada durante a transmissão, se a nova tiver o modo atual.
  Resolução e fps só mudam com a transmissão parada.
- O áudio acompanha a câmera: placa usa o áudio USB, celular usa o microfone dele.
- A taxa de bits sobe com a resolução e o fps (indicada em "Qualidade").
  4K pede Wi-Fi forte e esquenta o aparelho; nesse caso vale testar o H.265.
- 120 fps só aparece se o celular liberar no modo comum de câmera. O modo de câmera
  lenta do Android não é usado; "Diagnóstico e registro" mostra o que ele oferece.

## Ajustes de imagem

Os botões da lateral esquerda abrem um controle deslizante. Toque de novo no botão, ou na imagem,
para fechar. Cada câmera guarda os próprios ajustes, e tudo pode ser mudado durante a transmissão.

- **EXP**: exposição de -3 a +3 pontos, com o zero no centro.
- **ISO, OBT (obturador) e ÍRIS (abertura)**: nas câmeras do celular mexem no sensor, se o aparelho
  permitir. O Android só libera isso com a exposição automática desligada, então os três ficam
  manuais juntos; "Auto" devolve o controle à câmera. A íris só aparece se a lente tiver mais de uma abertura.
- Na placa de captura não há sensor: o **ISO** é um ganho digital, e 400 é a imagem como ela chega.
- **FOCO** (câmeras do celular com foco ajustável):
  - *Auto*: contínuo na cena toda. Com o painel aberto, um toque na imagem trava o foco naquele ponto.
  - *Área*: foca no ponto tocado e trava (verde: travado; vermelho: não conseguiu). Toque em outro ponto para mudar.
  - *Pessoa*: segue o rosto marcado em verde; toque em outro rosto para trocar. Depende de a câmera detectar
    rostos: de costas, o foco fica onde a pessoa estava por alguns segundos e depois volta à cena toda.
  - *Manual*: controle deslizante de perto (esquerda) a infinito (direita).
- **SAT** e **VIB**: saturação e vibração (a vibração age mais nas cores apagadas).
- **LUT**: importa arquivos `.cube` (3D ou 1D) e ajusta a intensidade. Importe com a transmissão parada.

## Grades

No menu, em **Grade na tela**: regra dos terços, com ou sem diagonais. Aparece só no celular, não no OBS.

## Se não transmitir

O aviso no canto inferior esquerdo diz o motivo. No menu, "Diagnóstico e registro" > **Copiar**
gera o relatório com o que aconteceu.
