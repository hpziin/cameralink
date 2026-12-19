# CameraLink PC (Windows)

Receptor do CameraLink em programa `.exe`, com:

- **Escolha da câmera no próprio app**: Frontal, Traseira ou Dividido (quando o celular está em modo "Ambas").
- **Ocultar interface**: deixa só a imagem da câmera, sem barra de título nem botões. Para voltar: duplo clique na imagem, `Esc`, `F11` ou botão direito → "Mostrar interface". Clique e arraste move a janela; botão direito também liga "Sempre no topo".
- **Câmera virtual**: a imagem aparece como webcam no app **Câmera** do Windows, Zoom, Teams, Discord, etc.

## Requisito para a câmera virtual

Instale o **OBS Studio** (gratuito, obsproject.com) **uma vez**. Ele registra o driver "OBS Virtual Camera". Não precisa deixar o OBS aberto.

## Como usar

1. O servidor do CameraLink precisa estar rodando (`npm start` na pasta `server`).
2. No celular: app CameraLink → Compartilhar câmera → Iniciar.
3. Abra `CameraLinkPC.exe`, digite o endereço do servidor (ex.: `192.168.0.10:8080`) e o código de 6 dígitos. Toque em **Permitir** no celular.
4. Marque **Câmera virtual**. No app Câmera do Windows, clique no ícone de trocar de câmera (ou Configurações → Câmeras) e escolha **OBS Virtual Camera**.

A câmera virtual funciona mesmo com a janela minimizada ou com a interface oculta. Enquanto o celular não conecta, ela mostra uma tela preta com um aviso.

## Limites conhecidos

- O áudio toca nas caixas do PC (opção "Som"), mas **não** vira microfone virtual.
- A troca entre frontal/traseira é feita no PC apenas quando o celular envia as duas ("Ambas"). Com uma câmera só, troque no app do celular.
- Não gera o `.exe` fora do Windows: use o workflow `build-exe.yml` (GitHub Actions) ou rode `pyinstaller` num Windows.

## Rodar sem compilar (Python 3.11 no Windows)

    pip install -r requirements.txt
    python cameralink_pc.py
