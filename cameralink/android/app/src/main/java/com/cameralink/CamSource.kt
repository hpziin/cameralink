package com.cameralink

import android.os.SystemClock
import android.util.Size
import androidx.camera.core.AspectRatio
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import org.webrtc.JavaI420Buffer
import org.webrtc.PeerConnectionFactory
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Uma câmera real (CameraX) alimentando uma faixa de vídeo WebRTC.
 *
 * O CameraX entrega quadros YUV_420_888 pelo ImageAnalysis; aqui eles são convertidos para I420
 * e entregues ao WebRTC (VideoSource). Nada é simulado: são os quadros reais do sensor.
 */
class CamSource(val label: String, factory: PeerConnectionFactory) {

    val videoSource: VideoSource = factory.createVideoSource(false)
    val track: VideoTrack = factory.createVideoTrack("video_$label", videoSource)

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile private var minIntervalNs = 0L
    private var lastFrameNs = 0L

    init {
        videoSource.capturerObserver.onCapturerStarted(true)
    }

    /** Cria o caso de uso do CameraX (um novo a cada vez que resolução/FPS mudam). */
    fun newAnalysis(size: Size, fps: Int): ImageAnalysis {
        minIntervalNs = (1_000_000_000L / fps * 0.9).toLong()
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy(AspectRatio.RATIO_16_9, AspectRatioStrategy.FALLBACK_RULE_AUTO))
            .setResolutionStrategy(
                ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            )
            .build()
        return ImageAnalysis.Builder()
            .setResolutionSelector(selector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
            .also { it.setAnalyzer(executor) { image -> onImage(image) } }
    }

    private fun onImage(image: ImageProxy) {
        try {
            val nowNs = SystemClock.elapsedRealtimeNanos()
            if (nowNs - lastFrameNs < minIntervalNs) return // limita ao FPS escolhido
            lastFrameNs = nowNs
            if (image.planes.size < 3) return

            val w = image.width
            val h = image.height
            val buffer = JavaI420Buffer.allocate(w, h)
            copyPlane(image.planes[0], buffer.dataY, buffer.strideY, w, h)
            copyPlane(image.planes[1], buffer.dataU, buffer.strideU, (w + 1) / 2, (h + 1) / 2)
            copyPlane(image.planes[2], buffer.dataV, buffer.strideV, (w + 1) / 2, (h + 1) / 2)

            val frame = VideoFrame(buffer, image.imageInfo.rotationDegrees, nowNs)
            videoSource.capturerObserver.onFrameCaptured(frame)
            frame.release()
        } finally {
            image.close()
        }
    }

    private fun copyPlane(src: ImageProxy.PlaneProxy, dst: ByteBuffer, dstStride: Int, width: Int, height: Int) {
        val s = src.buffer.duplicate()
        val d = dst.duplicate()
        val rowStride = src.rowStride
        val pixelStride = src.pixelStride
        if (pixelStride == 1) {
            for (row in 0 until height) {
                s.limit(minOf(s.capacity(), row * rowStride + width))
                s.position(row * rowStride)
                d.position(row * dstStride)
                d.put(s)
            }
        } else {
            // planos U/V intercalados (NV12/NV21): copia um byte a cada pixelStride
            for (row in 0 until height) {
                val sBase = row * rowStride
                val dBase = row * dstStride
                for (col in 0 until width) {
                    d.put(dBase + col, s.get(sBase + col * pixelStride))
                }
            }
        }
    }

    fun dispose() {
        runCatching { videoSource.capturerObserver.onCapturerStopped() }
        executor.shutdown()
        runCatching { track.dispose() }
        runCatching { videoSource.dispose() }
    }
}
