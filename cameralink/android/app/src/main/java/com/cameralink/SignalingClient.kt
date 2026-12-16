package com.cameralink

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Cliente WebSocket para o servidor de sinalização (wss:// = criptografado). */
class SignalingClient(
    private val url: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onOpen()
        fun onMessage(json: JSONObject)
        fun onClosed(reason: String)
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private var socket: WebSocket? = null
    @Volatile private var closed = false

    fun connect() {
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen()

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { JSONObject(text) }.getOrNull()?.let(listener::onMessage)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = notifyClosed("closed")

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                notifyClosed(t.message ?: "failure")
        })
    }

    private fun notifyClosed(reason: String) {
        if (closed) return
        closed = true
        listener.onClosed(reason)
    }

    fun send(obj: JSONObject) {
        socket?.send(obj.toString())
    }

    fun close() {
        closed = true // fechamento intencional: não notificar
        socket?.close(1000, "bye")
        client.dispatcher.executorService.shutdown()
    }
}
