package org.loopremote.watch

import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal class WatchStream(
    private val ready: () -> Boolean,
    private val task: (String) -> Unit,
    private val status: (String) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var socket: WebSocket? = null
    private var open = false
    private var delay = 1000L
    private val heartbeat = Runnable { report() }

    fun start(target: Connection) {
        stop()
        task("等待连接")
        delay = 1000L
        connect(target)
    }

    private fun connect(target: Connection) {
        val url = target.endpoint.trimEnd('/').replaceFirst("https://", "wss://")
        val request = Request.Builder().url("$url/v1/sim/ws/watch")
            .header("Authorization", "Bearer ${target.simulator}").build()
        val started = SystemClock.elapsedRealtime()
        val pending = mutableMapOf<String, Long>()
        status("正在连接 WSS")
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                main.post {
                    if (socket !== webSocket) return@post
                    open = true
                    delay = 1000L
                    status("握手 ${SystemClock.elapsedRealtime() - started} ms")
                    task("等待探针")
                    report()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                main.post {
                    if (socket !== webSocket) return@post
                    val frame = runCatching { JSONObject(text) }.getOrNull() ?: return@post
                    when (frame.optString("type")) {
                        "probe" -> {
                            val id = frame.optString("probe_id")
                            if (!idPattern.matches(id)) return@post
                            // 仅回送合成探针编号，不访问蓝牙。
                            pending[id] = SystemClock.elapsedRealtime()
                            task("正在回送探针")
                            webSocket.send(JSONObject().put("type", "receipt").put("probe_id", id).toString())
                        }
                        "confirmed" -> {
                            val sent = pending.remove(frame.optString("probe_id")) ?: return@post
                            task("回执往返 ${SystemClock.elapsedRealtime() - sent} ms")
                        }
                        "error" -> task("探针未确认")
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                retry(webSocket, code == 1008)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                retry(webSocket, response?.code == 403 || response?.code == 401)
            }

            private fun retry(failed: WebSocket, denied: Boolean) {
                main.post {
                    if (socket !== failed) return@post
                    open = false
                    socket = null
                    task("暂停")
                    main.removeCallbacks(heartbeat)
                    if (denied) {
                        status("令牌无效")
                    } else {
                        status("未连接 · 重试中")
                        main.postDelayed({ connect(target) }, delay)
                        delay = (delay * 2).coerceAtMost(30000L)
                    }
                }
            }
        })
    }

    fun report() {
        // 握手期间不向发送队列写入中间状态，onOpen 会读取最新的蓝牙状态。
        if (!open) return
        main.removeCallbacks(heartbeat)
        val current = socket ?: return
        val state = if (ready()) "connected" else "disconnected"
        current.send(JSONObject().put("type", "link").put("state", state).toString())
        main.postDelayed(heartbeat, 15000L)
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        open = false
        socket?.close(1000, null)
        socket = null
    }

    private companion object {
        val idPattern = Regex("[A-Za-z0-9_.:-]{1,128}")
        val client = OkHttpClient.Builder().followRedirects(false)
            .pingInterval(30, TimeUnit.SECONDS).build()
    }
}
