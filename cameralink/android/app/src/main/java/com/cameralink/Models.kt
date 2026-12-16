package com.cameralink

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Size

enum class CameraMode { FRONT, BACK, BOTH }

enum class Phase { IDLE, CONNECTING, WAITING, LIVE, ERROR }

data class StreamSettings(
    val mode: CameraMode = CameraMode.BACK,
    val resolution: Int = 720,   // 480, 720 ou 1080
    val fps: Int = 30,           // 15, 24 ou 30
    val quality: Int = 1,        // 0 = baixa, 1 = média, 2 = alta
    val audio: Boolean = true,
    val torch: Boolean = false,
    val serverUrl: String = "",
)

/** Resolução pedida ao CameraX. Em câmera dupla o Android só garante até 720p por câmera. */
fun StreamSettings.targetSize(): Size {
    val res = if (mode == CameraMode.BOTH) minOf(resolution, 720) else resolution
    return when (res) {
        480 -> Size(854, 480)
        720 -> Size(1280, 720)
        else -> Size(1920, 1080)
    }
}

/** Taxa máxima enviada ao WebRTC, por câmera (bits/s). */
fun StreamSettings.maxBitrateBps(): Int {
    val res = if (mode == CameraMode.BOTH) minOf(resolution, 720) else resolution
    val kbps = when (res) {
        480 -> intArrayOf(800, 1200, 1800)
        720 -> intArrayOf(1500, 2500, 4000)
        else -> intArrayOf(3000, 5000, 8000)
    }
    return kbps[quality.coerceIn(0, 2)] * 1000
}

data class UiState(
    val phase: Phase = Phase.IDLE,
    val message: String = "",
    val code: String = "",
    val address: String = "",
    val codeExpiresAtMs: Long = 0L,
    val viewers: Int = 0,
    val pending: List<String> = emptyList(),
    val torchAvailable: Boolean = false,
)

data class ServerAddress(val http: String, val ws: String)

/**
 * Aceita "192.168.0.10:8080", "meu-servidor.com" ou URLs completas.
 * Sem protocolo: IP/localhost/.local usam http; domínios usam https.
 */
fun parseServer(input: String): ServerAddress? {
    var s = input.trim().trimEnd('/')
    if (s.isEmpty()) return null
    if (!s.contains("://")) {
        val host = s.substringBefore('/').substringBefore(':')
        val local = host == "localhost" || host.endsWith(".local") ||
            Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(host)
        s = (if (local) "http://" else "https://") + s
    }
    val isHttps = s.startsWith("https://")
    if (!isHttps && !s.startsWith("http://")) return null
    val host = runCatching { java.net.URI(s).host }.getOrNull()
    if (host.isNullOrEmpty()) return null
    val ws = if (isHttps) "wss://" + s.removePrefix("https://") else "ws://" + s.removePrefix("http://")
    return ServerAddress(http = s, ws = ws)
}

data class Capabilities(
    val hasFront: Boolean,
    val hasBack: Boolean,
    val concurrent: Boolean,
    val backFlash: Boolean,
) {
    companion object {
        fun detect(ctx: Context): Capabilities = runCatching {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val facing = HashMap<String, Int?>()
            var flash = false
            for (id in cm.cameraIdList) {
                val ch = cm.getCameraCharacteristics(id)
                val f = ch.get(CameraCharacteristics.LENS_FACING)
                facing[id] = f
                if (f == CameraCharacteristics.LENS_FACING_BACK &&
                    ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                ) flash = true
            }
            val front = facing.values.any { it == CameraCharacteristics.LENS_FACING_FRONT }
            val back = facing.values.any { it == CameraCharacteristics.LENS_FACING_BACK }
            var concurrent = false
            if (Build.VERSION.SDK_INT >= 30) {
                concurrent = cm.concurrentCameraIds.any { set ->
                    set.any { facing[it] == CameraCharacteristics.LENS_FACING_FRONT } &&
                        set.any { facing[it] == CameraCharacteristics.LENS_FACING_BACK }
                }
            }
            Capabilities(front, back, concurrent, flash)
        }.getOrDefault(Capabilities(hasFront = true, hasBack = true, concurrent = false, backFlash = false))
    }
}

object Prefs {
    private const val FILE = "cameralink"

    fun load(ctx: Context): StreamSettings {
        val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return StreamSettings(
            mode = runCatching { CameraMode.valueOf(p.getString("mode", "BACK")!!) }.getOrDefault(CameraMode.BACK),
            resolution = p.getInt("resolution", 720),
            fps = p.getInt("fps", 30),
            quality = p.getInt("quality", 1),
            audio = p.getBoolean("audio", true),
            torch = false,
            serverUrl = p.getString("server", "") ?: "",
        )
    }

    fun save(ctx: Context, s: StreamSettings) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString("mode", s.mode.name)
            .putInt("resolution", s.resolution)
            .putInt("fps", s.fps)
            .putInt("quality", s.quality)
            .putBoolean("audio", s.audio)
            .putString("server", s.serverUrl)
            .apply()
    }
}
