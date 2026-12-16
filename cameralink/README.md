# CameraLink

Transforma um celular Android em uma câmera ao vivo. O vídeo (câmera frontal, traseira ou as duas ao mesmo tempo) e o áudio chegam em qualquer navegador por **WebRTC**, na mesma rede Wi-Fi ou pela internet.

```
cameralink/
├── server/     Servidor de sinalização (Node.js + WebSocket) e site receptor (public/)
├── android/    App Android (Kotlin, Jetpack Compose, CameraX, WebRTC)
├── deploy/     docker-compose com HTTPS (Caddy) + TURN (coturn) para uso pela internet
└── .github/    Workflow que compila o APK no GitHub
```

## Estado do projeto (leia antes)

| Parte | Situação |
|---|---|
| Servidor + protocolo de sinalização | **Testado**: criação de código, aprovação, repasse de SDP/ICE, bloqueio por tentativas, credenciais TURN temporárias, proteção contra path traversal. |
| Site receptor | Escrito e com sintaxe verificada. **Não testado em navegador** com um celular real. |
| App Android | Escrito por completo, mas **nunca foi compilado nem executado**: onde foi gerado não há Android SDK nem acesso à internet. É provável que o primeiro build peça pequenos ajustes (versões de bibliotecas, nomes de API). |
| APK | **Não está incluído**. O workflow do GitHub (abaixo) compila o APK por você em ~5 minutos. |

A câmera dupla depende do aparelho (precisa de Android 11+ e suporte a câmeras simultâneas do fabricante). Se o aparelho não suportar, o app desabilita "Ambas".

---

## 1. Rodar o servidor (rede Wi-Fi local)

Requer Node.js 18+.

```bash
cd server
npm install
npm start          # http://0.0.0.0:8080
```

Descubra o IP do PC na rede (`ipconfig` no Windows, `ip a` no Linux/macOS), por exemplo `192.168.0.10`. O site receptor abre em `http://192.168.0.10:8080`.

Variáveis opcionais: `PORT`, `CODE_TTL_SECONDS` (padrão 600), `MAX_VIEWERS` (padrão 3), `STUN_URLS`, `TURN_URLS`, `TURN_SECRET`, `TLS_CERT`/`TLS_KEY`.

## 2. Gerar o APK

**Opção A, GitHub (sem instalar nada):**
1. Crie um repositório no GitHub e envie esta pasta inteira (`git init`, `git add .`, `git commit`, `git push`).
2. Aba **Actions → Build APK → Run workflow**.
3. Ao terminar, baixe o artefato **CameraLink-APK** (`app-debug.apk`).

**Opção B, Android Studio:** abra a pasta `android/`, aguarde o sync do Gradle e use **Build → Build APK(s)**. O arquivo fica em `android/app/build/outputs/apk/debug/app-debug.apk`.

Instale no celular (permita "instalar apps desconhecidos"). O APK de debug já vem assinado e aceita `http://` para testes em Wi-Fi local. Para publicar ou distribuir, gere um build *release* assinado com o seu keystore.

## 3. Testar celular → PC (mesma rede Wi-Fi)

1. Servidor rodando no PC (passo 1). Celular e PC no mesmo Wi-Fi.
2. No app, toque em **📡 Compartilhar câmera**, no campo **Servidor** digite `192.168.0.10:8080` (o IP do seu PC) e toque em **Iniciar compartilhamento**. Autorize câmera e microfone.
3. O app mostra o **código de 6 dígitos**, o **QR Code** e o endereço.
4. No PC, abra `http://192.168.0.10:8080`, digite o código e clique em **Conectar dispositivo**.
5. No celular aparece "Alguém quer assistir": toque em **Permitir**.
6. O vídeo aparece no PC. Teste: tela cheia, volume, trocar câmera no app, modo **Ambas** (abas Frontal/Traseira/Dividido), **Desconectar**.

O QR Code contém um link (`…/?code=123456`): escanear com a câmera comum de outro celular abre o site já conectando. O botão "Escanear QR Code" do site usa o `BarcodeDetector` do navegador (Chrome/Edge) e só funciona em HTTPS ou `localhost`.

## 4. Usar pela internet

Para redes diferentes são necessários **HTTPS** (o navegador só libera certos recursos e o Android bloqueia `http://` fora do APK de debug) e um servidor **TURN** (muitas redes móveis e roteadores não permitem conexão direta).

No servidor (VPS com IP público e um domínio apontando para ele):

```bash
cd deploy
cp .env.example .env     # preencha DOMAIN, PUBLIC_IP e TURN_SECRET (openssl rand -hex 24)
docker compose up -d
```

Isso sobe o CameraLink, o HTTPS automático (Caddy) e o coturn. Libere no firewall: `80/tcp`, `443/tcp`, `3478/tcp+udp` e `49160-49200/udp`. No app, use `https://seu-dominio.com` como servidor.

Alternativa rápida só para testar: um túnel HTTPS (por exemplo `cloudflared tunnel --url http://localhost:8080`) cobre o HTTPS, mas não o TURN.

## 5. Como funciona

```
 Celular (app)                 Servidor                  Navegador (PC)
 CameraX ─► WebRTC ──wss──►  sinalização  ◄──wss──  RTCPeerConnection
                │              (só SDP/ICE)                  ▲
                └──────────── vídeo/áudio (DTLS-SRTP) ───────┘   direto ou via TURN
```

- O vídeo não passa pelo servidor de sinalização.
- O celular gera um código de 6 dígitos, aleatório e temporário (10 min para novas conexões; renovável).
- Cada espectador precisa ser **aprovado no celular**.
- Cada câmera é uma faixa WebRTC com um id de stream (`front`/`back`) que o site usa para montar as visões.
- Mensagens de sinalização: `create`, `join`, `decision`, `signal` (`offer`/`answer`/`candidate`/`meta`/`reset`), `stop`, `leave`.

## 6. Segurança e privacidade

- Câmera e microfone só são acessados depois da permissão do Android, ao tocar em Iniciar.
- Enquanto transmite: notificação permanente "CameraLink está transmitindo" com botão **Parar**, tela acesa e monitor local do que está sendo enviado.
- Botão **Encerrar** desliga câmera, microfone e conexões na hora.
- Criptografia: WebRTC é sempre criptografado (DTLS-SRTP); a sinalização usa `wss://` quando o servidor tem HTTPS.
- Códigos de 6 dígitos expiram e há bloqueio por IP após 8 tentativas erradas em 1 minuto. Mesmo com o código correto, o dono do celular precisa aprovar.
- O servidor envia credenciais TURN temporárias (válidas por 1 hora), nunca a senha fixa.
- Aviso: se você expor o servidor sem HTTPS, a sinalização trafega sem criptografia (o vídeo continua criptografado).

## 7. Problemas comuns

| Sintoma | O que verificar |
|---|---|
| App diz "conexão perdida" ou "servidor inválido" | Endereço correto? PC e celular na mesma rede? Firewall do PC liberando a porta 8080? |
| Site fica em "Aguardando vídeo…" ou "Falha na conexão" | Redes diferentes sem TURN. Configure o passo 4. |
| "Ambas" desabilitado | O aparelho não suporta duas câmeras simultâneas. |
| Sem som no PC | Clique na página (os navegadores exigem interação) e confira o volume. |
| O build do Gradle falha por versão de biblioteca | Ajuste a versão em `android/app/build.gradle.kts` (principalmente `io.github.webrtc-sdk:android`). |
