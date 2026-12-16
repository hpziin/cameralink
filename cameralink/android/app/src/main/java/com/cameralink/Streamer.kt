package com.cameralink

import android.content.Context
import android.content.Intent
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Motor de transmissão: servidor de sinalização + câmeras (CameraX) + WebRTC.
 * Vive em um objeto único para continuar funcionando enquanto o serviço em primeiro plano estiver ativo.
 * Todas as operações de estado acontecem na thread principal.
 */
object Streamer : LifecycleOwner {

    private lateinit var app: Context
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    val state = MutableStateFlow(UiState())
    val settings = MutableStateFlow(StreamSettings())
    /** Faixas locais (para o monitor na tela). Chaves: "main", "front", "back". */
    val localTracks = MutableStateFlow<Map<String, VideoTrack>>(emptyMap())

    val caps: Capabilities by lazy { Capabilities.detect(app) }
    val eglBase: EglBase by lazy { EglBase.create() }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val http = OkHttpClient()

    private var factory: PeerConnectionFactory? = null
    private var signaling: SignalingClient? = null
    private var iceServers: List<PeerConnection.IceServer> = emptyList()
    private var httpBase = ""

    private var cameraProvider: ProcessCameraProvider? = null
    private var cameras: List<Camera> = emptyList()
    private val sources = LinkedHashMap<String, CamSource>()
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var mediaStarted = false

    private val peers = HashMap<String, PeerConnection>()
    private val accepted = LinkedHashSet<String>()
    private val connected = HashSet<String>()

    fun init(context: Context) {
        app = context.applicationContext
        settings.value = Prefs.load(app)
    }

    // ------------------------------------------------------------------ ciclo de vida

    fun isActive(): Boolean = state.value.phase.let { it != Phase.IDLE && it != Phase.ERROR }

    /** Chamado pelo StreamService depois de entrar em primeiro plano. */
    fun start() {
        scope.launch {
            if (isActive()) return@launch
            val s = settings.value
            val addr = parseServer(s.serverUrl)
            if (addr == null) {
                fail("Endereço do servidor inválido. Digite, por exemplo, 192.168.0.10:8080")
                return@launch
            }
            Prefs.save(app, s)
            state.value = UiState(phase = Phase.CONNECTING, message = "Conectando ao servidor…")
            registry.currentState = Lifecycle.State.RESUMED
            httpBase = addr.http
            try {
                ensureFactory()
                iceServers = loadIceServers(addr.http)
            } catch (e: Throwable) {
                fail("Não foi possível iniciar o WebRTC: ${e.message}")
                return@launch
            }
            signaling = SignalingClient(addr.ws, object : SignalingClient.Listener {
                override fun onOpen() {
                    signaling?.send(JSONObject().put("type", "create"))
                }

                override fun onMessage(json: JSONObject) {
                    scope.launch { handleMessage(json) }
                }

                override fun onClosed(reason: String) {
                    scope.launch { if (isActive()) fail("A conexão com o servidor foi perdida.") }
                }
            }).also { it.connect() }
        }
    }

    /** Encerra tudo imediatamente: câmera, microfone, conexões e serviço. */
    fun stop() {
        scope.launch {
            signaling?.send(JSONObject().put("type", "stop"))
            teardown()
            state.value = UiState()
            app.stopService(Intent(app, StreamService::class.java))
        }
    }

    private suspend fun fail(message: String) {
        teardown()
        state.value = UiState(phase = Phase.ERROR, message = message)
        app.stopService(Intent(app, StreamService::class.java))
    }

    private suspend fun teardown() {
        mediaStarted = false
        for (pc in peers.values) runCatching { pc.close(); pc.dispose() }
        peers.clear(); accepted.clear(); connected.clear()
        stopMedia()
        signaling?.close()
        signaling = null
        if (registry.currentState.isAtLeast(Lifecycle.State.CREATED)) registry.currentState = Lifecycle.State.CREATED
    }

    // ------------------------------------------------------------------ mensagens do servidor

    private suspend fun handleMessage(msg: JSONObject) {
        when (msg.optString("type")) {
            "created" -> {
                val code = msg.getString("code")
                val ttl = msg.optLong("ttl", 600)
                state.value = state.value.copy(
                    code = code,
                    address = "$httpBase/?code=$code",
                    codeExpiresAtMs = System.currentTimeMillis() + ttl * 1000,
                )
                if (!mediaStarted) {
                    state.value = state.value.copy(phase = Phase.WAITING, message = "")
                    try {
                        startMedia()
                    } catch (e: Throwable) {
                        fail("Não foi possível abrir a câmera: ${e.message}")
                    }
                }
            }
            "viewer-request" -> {
                val id = msg.getString("viewerId")
                state.value = state.value.copy(pending = state.value.pending + id)
            }
            "viewer-accepted" -> {
                val id = msg.getString("viewerId")
                accepted += id
                createPeer(id)
            }
            "viewer-left" -> {
                val id = msg.getString("viewerId")
                removePeer(id)
                state.value = state.value.copy(pending = state.value.pending - id)
            }
            "signal" -> handleSignal(msg.optString("from"), msg.optJSONObject("data"))
            "error" -> fail("Erro do servidor: ${msg.optString("error")}")
        }
    }

    /** O dono do celular autoriza ou nega cada novo espectador. */
    fun decide(viewerId: String, allow: Boolean) {
        scope.launch {
            signaling?.send(
                JSONObject().put("type", "decision").put("viewerId", viewerId).put("allow", allow)
            )
            state.value = state.value.copy(pending = state.value.pending - viewerId)
        }
    }

    /** Gera um novo código de conexão (o anterior deixa de valer). */
    fun renewCode() {
        signaling?.send(JSONObject().put("type", "renew"))
    }

    // ------------------------------------------------------------------ configurações

    fun updateSettings(new: StreamSettings) {
        scope.launch {
            val old = settings.value
            var next = new
            if (!caps.concurrent && next.mode == CameraMode.BOTH) next = next.copy(mode = CameraMode.BACK)
            settings.value = next
            Prefs.save(app, next)
            if (!mediaStarted) return@launch

            try {
                val bothChanged = old.mode != next.mode && (old.mode == CameraMode.BOTH || next.mode == CameraMode.BOTH)
                when {
                    bothChanged || old.audio != next.audio -> restartMedia()
                    old.mode != next.mode || old.resolution != next.resolution || old.fps != next.fps -> {
                        bindCameras()
                        tuneAllSenders()
                        if (old.mode != next.mode) broadcastMeta()
                    }
                    old.quality != next.quality -> tuneAllSenders()
                }
                if (old.torch != next.torch) applyTorch()
            } catch (e: Throwable) {
                if (next.mode == CameraMode.BOTH) {
                    // Aparelho não suporta câmera dupla de verdade: volta para a traseira.
                    settings.value = next.copy(mode = CameraMode.BACK)
                    state.value = state.value.copy(message = "Seu aparelho não conseguiu abrir as duas câmeras ao mesmo tempo.")
                    runCatching { restartMedia() }.onFailure { fail("Falha na câmera: ${it.message}") }
                } else {
                    fail("Falha na câmera: ${e.message}")
                }
            }
        }
    }

    // ------------------------------------------------------------------ mídia (câmeras + áudio)

    private suspend fun startMedia() {
        val f = ensureFactory()
        val s = settings.value

        sources.clear()
        if (s.mode == CameraMode.BOTH) {
            sources["front"] = CamSource("front", f)
            sources["back"] = CamSource("back", f)
        } else {
            sources["main"] = CamSource("main", f)
        }
        if (s.audio) {
            audioSource = f.createAudioSource(MediaConstraints())
            audioTrack = f.createAudioTrack("audio0", audioSource)
        }
        mediaStarted = true
        bindCameras()
        localTracks.value = sources.mapValues { it.value.track }
    }

    private suspend fun stopMedia() {
        localTracks.value = emptyMap()
        runCatching { cameraProvider?.unbindAll() }
        cameras = emptyList()
        for (src in sources.values) src.dispose()
        sources.clear()
        runCatching { audioTrack?.dispose() }
        runCatching { audioSource?.dispose() }
        audioTrack = null
        audioSource = null
    }

    /** Muda o conjunto de faixas (modo de câmera ou áudio): refaz a mídia e renegocia com cada espectador. */
    private suspend fun restartMedia() {
        val ids = accepted.toList()
        for (id in ids) {
            peers.remove(id)?.let { runCatching { it.close(); it.dispose() } }
            connected -= id
            signaling?.send(signalTo(id, JSONObject().put("kind", "reset")))
        }
        stopMedia()
        startMedia()
        for (id in ids) createPeer(id)
        refreshState()
    }

    private suspend fun bindCameras() {
        val provider = cameraProvider
            ?: ProcessCameraProvider.getInstance(app).awaitResult(app).also { cameraProvider = it }
        provider.unbindAll()
        val s = settings.value
        val size = s.targetSize()

        if (s.mode == CameraMode.BOTH) {
            val front = sources.getValue("front")
            val back = sources.getValue("back")
            val frontCfg = ConcurrentCamera.SingleCameraConfig(
                CameraSelector.DEFAULT_FRONT_CAMERA,
                UseCaseGroup.Builder().addUseCase(front.newAnalysis(size, s.fps)).build(),
                this,
            )
            val backCfg = ConcurrentCamera.SingleCameraConfig(
                CameraSelector.DEFAULT_BACK_CAMERA,
                UseCaseGroup.Builder().addUseCase(back.newAnalysis(size, s.fps)).build(),
                this,
            )
            cameras = provider.bindToLifecycle(listOf(frontCfg, backCfg)).cameras
        } else {
            val selector = if (s.mode == CameraMode.FRONT) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            val camera = provider.bindToLifecycle(this, selector, sources.getValue("main").newAnalysis(size, s.fps))
            cameras = listOf(camera)
        }

        val hasFlash = backCamera()?.cameraInfo?.hasFlashUnit() == true
        state.value = state.value.copy(torchAvailable = hasFlash)
        if (!hasFlash && settings.value.torch) settings.value = settings.value.copy(torch = false)
        applyTorch()
    }

    private fun backCamera(): Camera? = when (settings.value.mode) {
        CameraMode.BOTH -> cameras.getOrNull(1)
        CameraMode.BACK -> cameras.getOrNull(0)
        CameraMode.FRONT -> null
    }

    private fun applyTorch() {
        val cam = backCamera() ?: return
        if (cam.cameraInfo.hasFlashUnit()) cam.cameraControl.enableTorch(settings.value.torch)
    }

    // ------------------------------------------------------------------ WebRTC (uma conexão por espectador)

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions()
        )
        val f = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()
        factory = f
        return f
    }

    private suspend fun loadIceServers(base: String): List<PeerConnection.IceServer> = withContext(Dispatchers.IO) {
        val list = mutableListOf<PeerConnection.IceServer>()
        try {
            http.newCall(Request.Builder().url("$base/config").build()).execute().use { r ->
                if (r.isSuccessful) {
                    val arr = JSONObject(r.body!!.string()).getJSONArray("iceServers")
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val urls = o.get("urls")
                        val urlList = if (urls is JSONArray) List(urls.length()) { urls.getString(it) } else listOf(urls.toString())
                        val b = PeerConnection.IceServer.builder(urlList)
                        if (o.has("username")) b.setUsername(o.getString("username")).setPassword(o.getString("credential"))
                        list += b.createIceServer()
                    }
                }
            }
        } catch (_: Exception) { /* usa o STUN padrão */ }
        if (list.isEmpty()) list += PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
        list
    }

    private fun createPeer(viewerId: String) {
        val f = factory ?: return
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val pc = f.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                signaling?.send(
                    signalTo(
                        viewerId,
                        JSONObject().put("kind", "candidate").put("candidate", c.sdp)
                            .put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex)
                    )
                )
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                scope.launch {
                    when (newState) {
                        PeerConnection.PeerConnectionState.CONNECTED -> connected += viewerId
                        PeerConnection.PeerConnectionState.DISCONNECTED,
                        PeerConnection.PeerConnectionState.FAILED,
                        PeerConnection.PeerConnectionState.CLOSED -> connected -= viewerId
                        else -> Unit
                    }
                    refreshState()
                }
            }

            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return

        peers[viewerId] = pc

        // Cada câmera vira uma faixa com o id de stream "front"/"back"/"main"; o receptor usa isso para os rótulos.
        for ((label, src) in sources) {
            pc.addTransceiver(
                src.track,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf(label)),
            )
        }
        audioTrack?.let {
            pc.addTransceiver(
                it,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("audio")),
            )
        }

        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription) {
                pc.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        signaling?.send(
                            signalTo(viewerId, JSONObject().put("kind", "offer").put("sdp", desc.description))
                        )
                        scope.launch { tune(pc); sendMeta(viewerId) }
                    }
                }, desc)
            }
        }, MediaConstraints())
    }

    private fun removePeer(viewerId: String) {
        accepted -= viewerId
        connected -= viewerId
        peers.remove(viewerId)?.let { runCatching { it.close(); it.dispose() } }
        refreshState()
    }

    private fun handleSignal(from: String, data: JSONObject?) {
        val pc = peers[from] ?: return
        data ?: return
        when (data.optString("kind")) {
            "answer" -> pc.setRemoteDescription(
                SimpleSdpObserver(),
                SessionDescription(SessionDescription.Type.ANSWER, data.getString("sdp")),
            )
            "candidate" -> pc.addIceCandidate(
                IceCandidate(data.optString("sdpMid"), data.optInt("sdpMLineIndex"), data.getString("candidate"))
            )
        }
    }

    private fun refreshState() {
        if (!mediaStarted) return
        val live = connected.isNotEmpty()
        state.value = state.value.copy(
            phase = if (live) Phase.LIVE else Phase.WAITING,
            viewers = connected.size,
        )
    }

    // ------------------------------------------------------------------ qualidade e metadados

    private fun tune(pc: PeerConnection) {
        val s = settings.value
        // runCatching: a conexão pode ter sido fechada entre o agendamento e a execução
        runCatching { for (sender in pc.senders) tuneSender(sender, s) }
    }

    private fun tuneAllSenders() {
        for (pc in peers.values) tune(pc)
    }

    private fun tuneSender(sender: RtpSender, s: StreamSettings) {
        if (sender.track()?.kind() != "video") return
        val p = sender.parameters
        if (p.encodings.isEmpty()) return
        for (e in p.encodings) {
            e.maxBitrateBps = s.maxBitrateBps()
            e.maxFramerate = s.fps
        }
        sender.parameters = p
    }

    private fun sendMeta(viewerId: String) {
        val active = if (settings.value.mode == CameraMode.FRONT) "front" else "back"
        signaling?.send(signalTo(viewerId, JSONObject().put("kind", "meta").put("active", active)))
    }

    private fun broadcastMeta() {
        for (id in accepted) sendMeta(id)
    }

    private fun signalTo(viewerId: String, data: JSONObject) =
        JSONObject().put("type", "signal").put("to", viewerId).put("data", data)

    // ------------------------------------------------------------------ utilidades

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }

    private suspend fun <T> ListenableFuture<T>.awaitResult(ctx: Context): T =
        suspendCancellableCoroutine { cont ->
            addListener({
                try {
                    cont.resume(get())
                } catch (e: Exception) {
                    cont.resumeWithException(e)
                }
            }, ContextCompat.getMainExecutor(ctx))
        }
}
