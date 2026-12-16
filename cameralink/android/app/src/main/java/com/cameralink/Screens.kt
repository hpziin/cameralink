package com.cameralink

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.delay
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

// ======================================================================= COMPARTILHAR

@Composable
fun ShareScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val st by Streamer.state.collectAsState()
    val s by Streamer.settings.collectAsState()
    val tracks by Streamer.localTracks.collectAsState()
    val caps = Streamer.caps
    val active = st.phase == Phase.CONNECTING || st.phase == Phase.WAITING || st.phase == Phase.LIVE

    // Tela sempre acesa enquanto transmite
    val view = LocalView.current
    DisposableEffect(active) {
        view.keepScreenOn = active
        onDispose { view.keepScreenOn = false }
    }

    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(active) {
        while (active) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (!granted(ctx, Manifest.permission.CAMERA)) {
            toast(ctx, "Sem a permissão da câmera não é possível transmitir.")
            return@rememberLauncherForActivityResult
        }
        val cur = Streamer.settings.value
        if (cur.audio && !granted(ctx, Manifest.permission.RECORD_AUDIO)) {
            Streamer.updateSettings(cur.copy(audio = false))
            toast(ctx, "Microfone não autorizado: a transmissão será sem áudio.")
        }
        ContextCompat.startForegroundService(
            ctx, Intent(ctx, StreamService::class.java).setAction(StreamService.ACTION_START)
        )
    }

    fun requestStart() {
        val perms = mutableListOf(Manifest.permission.CAMERA)
        if (s.audio) perms += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        permissionLauncher.launch(perms.toTypedArray())
    }

    // Autorização de cada novo espectador
    st.pending.firstOrNull()?.let { viewerId ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Alguém quer assistir") },
            text = { Text("Um navegador digitou o código e quer ver a sua câmera. Permitir a conexão?") },
            confirmButton = { TextButton(onClick = { Streamer.decide(viewerId, true) }) { Text("Permitir") } },
            dismissButton = { TextButton(onClick = { Streamer.decide(viewerId, false) }) { Text("Negar") } },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack, enabled = !active) { Text("← Voltar") }
            Spacer(Modifier.weight(1f))
            Text("Compartilhar câmera", fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Spacer(Modifier.weight(1f))
            Spacer(Modifier.size(72.dp))
        }

        StatusPill(st, s)

        if (active) {
            // monitor local: o que está sendo enviado
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                for ((label, track) in tracks) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(if (tracks.size > 1) 200.dp else 240.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color.Black)
                    ) {
                        LocalMonitor(track, mirror = label == "front" || (label == "main" && s.mode == CameraMode.FRONT))
                    }
                }
            }
            ConnectionCard(st, now, ctx)
        }

        SectionTitle("Câmeras")
        ChipRow(
            options = listOf(
                Opt("Frontal", CameraMode.FRONT, caps.hasFront),
                Opt("Traseira", CameraMode.BACK, caps.hasBack),
                Opt("Ambas", CameraMode.BOTH, caps.concurrent),
            ),
            selected = s.mode,
            onSelect = { Streamer.updateSettings(s.copy(mode = it)) },
        )
        if (!caps.concurrent) Hint("Este aparelho não permite usar as duas câmeras ao mesmo tempo.")

        if (active && st.torchAvailable) {
            ToggleRow("Flash (lanterna)", s.torch) { Streamer.updateSettings(s.copy(torch = it)) }
        }
        ToggleRow("Enviar áudio (microfone)", s.audio) { Streamer.updateSettings(s.copy(audio = it)) }

        SectionTitle("Resolução")
        ChipRow(
            options = listOf(Opt("480p", 480), Opt("720p", 720), Opt("1080p", 1080)),
            selected = s.resolution,
            onSelect = { Streamer.updateSettings(s.copy(resolution = it)) },
        )
        if (s.mode == CameraMode.BOTH && s.resolution > 720) Hint("Com duas câmeras, o limite é 720p por câmera.")

        SectionTitle("Taxa de quadros (FPS)")
        ChipRow(
            options = listOf(Opt("15", 15), Opt("24", 24), Opt("30", 30)),
            selected = s.fps,
            onSelect = { Streamer.updateSettings(s.copy(fps = it)) },
        )

        SectionTitle("Qualidade da imagem")
        ChipRow(
            options = listOf(Opt("Baixa", 0), Opt("Média", 1), Opt("Alta", 2)),
            selected = s.quality,
            onSelect = { Streamer.updateSettings(s.copy(quality = it)) },
        )

        SectionTitle("Servidor")
        var url by remember { mutableStateOf(s.serverUrl) }
        OutlinedTextField(
            value = url,
            onValueChange = { url = it; Streamer.updateSettings(s.copy(serverUrl = it)) },
            enabled = !active,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Endereço do servidor CameraLink") },
            placeholder = { Text("192.168.0.10:8080 ou https://meu-dominio.com") },
            shape = RoundedCornerShape(14.dp),
        )

        Button(
            onClick = { if (active) Streamer.stop() else requestStart() },
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(50),
            colors = ButtonDefaults.buttonColors(containerColor = if (active) Red else Blue),
        ) {
            Text(
                if (active) "■  Encerrar compartilhamento" else "▶  Iniciar compartilhamento",
                fontSize = 16.sp, fontWeight = FontWeight.Bold,
            )
        }
        Hint("A câmera e o microfone só ficam ligados enquanto o compartilhamento estiver ativo. Uma notificação permanente avisa quando estão em uso, e cada espectador precisa da sua autorização.")
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun StatusPill(st: UiState, s: StreamSettings) {
    val (color, text) = when (st.phase) {
        Phase.IDLE -> TextMuted to "Pronto para transmitir"
        Phase.CONNECTING -> Amber to "Conectando ao servidor…"
        Phase.WAITING -> Amber to "Câmera ativa · aguardando espectador"
        Phase.LIVE -> Green to "AO VIVO · ${st.viewers} espectador${if (st.viewers == 1) "" else "es"}"
        Phase.ERROR -> Red to st.message.ifEmpty { "Erro" }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Panel)
            .border(1.dp, Line, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
        Spacer(Modifier.size(10.dp))
        Column {
            Text(text, fontWeight = FontWeight.SemiBold)
            if (st.message.isNotEmpty() && st.phase != Phase.ERROR) Text(st.message, color = TextMuted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun ConnectionCard(st: UiState, now: Long, ctx: Context) {
    if (st.code.isEmpty()) return
    val remaining = ((st.codeExpiresAtMs - now) / 1000).coerceAtLeast(0)
    val qr = remember(st.address) { qrBitmap(st.address, 560) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Panel)
            .border(1.dp, Line, RoundedCornerShape(20.dp))
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Código de conexão", color = TextMuted, fontSize = 13.sp)
        Text(
            st.code.chunked(3).joinToString(" "),
            fontSize = 40.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 6.sp,
            fontFamily = FontFamily.Monospace, color = Blue,
        )
        Image(
            bitmap = qr.asImageBitmap(),
            contentDescription = "QR Code de conexão",
            modifier = Modifier.size(200.dp).clip(RoundedCornerShape(12.dp)),
        )
        Text("No computador, abra:", color = TextMuted, fontSize = 13.sp)
        Text(
            st.address.substringBefore("/?code="),
            fontFamily = FontFamily.Monospace, fontSize = 14.sp, textAlign = TextAlign.Center,
        )
        Text(
            if (remaining > 0) "Novos espectadores podem entrar por mais %d:%02d".format(remaining / 60, remaining % 60)
            else "Código expirado para novas conexões. Gere um novo.",
            color = if (remaining > 0) TextMuted else Amber, fontSize = 12.sp, textAlign = TextAlign.Center,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { copy(ctx, st.address) }, shape = RoundedCornerShape(50)) { Text("Copiar link") }
            OutlinedButton(onClick = { share(ctx, st.address) }, shape = RoundedCornerShape(50)) { Text("Enviar") }
            OutlinedButton(onClick = { Streamer.renewCode() }, shape = RoundedCornerShape(50)) { Text("Novo código") }
        }
    }
}

@Composable
private fun LocalMonitor(track: VideoTrack, mirror: Boolean) {
    val rendererState = remember { mutableStateOf<SurfaceViewRenderer?>(null) }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { c ->
            SurfaceViewRenderer(c).apply {
                init(Streamer.eglBase.eglBaseContext, null)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                setEnableHardwareScaler(true)
                setMirror(mirror)
                rendererState.value = this
            }
        },
        update = { it.setMirror(mirror) },
        onRelease = { runCatching { it.release() } },
    )
    val renderer = rendererState.value
    DisposableEffect(track, renderer) {
        if (renderer != null) runCatching { track.addSink(renderer) }
        onDispose { if (renderer != null) runCatching { track.removeSink(renderer) } }
    }
}

// ======================================================================= RECEBER (WebView com o site receptor)

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ReceiveScreen(onBack: () -> Unit) {
    val s by Streamer.settings.collectAsState()
    var url by remember { mutableStateOf(s.serverUrl) }
    var openUrl by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { if (openUrl != null) openUrl = null else onBack() }) { Text("← Voltar") }
            Spacer(Modifier.weight(1f))
            Text("Receber transmissão", fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Spacer(Modifier.size(72.dp))
        }
        val target = openUrl
        if (target == null) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Abre o site receptor do seu servidor CameraLink neste aparelho. Depois, digite o código exibido no celular que está transmitindo.", color = TextMuted)
                OutlinedTextField(
                    value = url, onValueChange = { url = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(), label = { Text("Endereço do servidor") },
                    shape = RoundedCornerShape(14.dp),
                )
                Button(
                    onClick = {
                        val addr = parseServer(url)
                        if (addr == null) {
                            // endereço inválido: não abre nada
                        } else {
                            Streamer.updateSettings(Streamer.settings.value.copy(serverUrl = url))
                            openUrl = addr.http
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(50),
                ) { Text("Abrir receptor", fontWeight = FontWeight.Bold) }
            }
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { c ->
                    WebView(c).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        webViewClient = WebViewClient()
                        webChromeClient = object : WebChromeClient() {
                            // O receptor não precisa de câmera/microfone: nega qualquer pedido.
                            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
                        }
                        setBackgroundColor(android.graphics.Color.BLACK)
                        loadUrl(target)
                    }
                },
                onRelease = { it.destroy() },
            )
        }
    }
}

// ======================================================================= componentes pequenos

private data class Opt<T>(val label: String, val value: T, val enabled: Boolean = true)

@Composable
private fun <T> ChipRow(options: List<Opt<T>>, selected: T, onSelect: (T) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (o in options) {
            FilterChip(
                selected = o.value == selected,
                onClick = { onSelect(o.value) },
                enabled = o.enabled,
                label = { Text(o.label) },
                shape = RoundedCornerShape(50),
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = Blue,
                    selectedLabelColor = Color.White,
                ),
            )
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Panel)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f))
        Switch(
            checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = Blue),
        )
    }
}

@Composable
private fun SectionTitle(text: String) = Text(text, color = TextMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)

@Composable
private fun Hint(text: String) = Text(text, color = TextMuted, fontSize = 12.sp)

private fun granted(ctx: Context, permission: String) =
    ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED

private fun toast(ctx: Context, text: String) = Toast.makeText(ctx, text, Toast.LENGTH_LONG).show()

private fun copy(ctx: Context, text: String) {
    (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
        .setPrimaryClip(ClipData.newPlainText("CameraLink", text))
    toast(ctx, "Link copiado")
}

private fun share(ctx: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    ctx.startActivity(Intent.createChooser(send, "Enviar link").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

private fun qrBitmap(text: String, size: Int): Bitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 2))
    val pixels = IntArray(size * size) { i ->
        if (matrix.get(i % size, i / size)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
}
