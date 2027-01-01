package org.loopremote.watch

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

internal class WatchBridge(
    private val storage: ConnectionStore,
    private val bluetooth: BluetoothCheck,
    private val changed: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var socket: WebSocket? = null
    private var session: BridgeConversation? = null
    private var config: Connection? = null
    private var address = ""
    private var pairingUntil = 0L
    private var backoff = 1000L
    private lateinit var activity: BridgeHeartbeat
    var message: String? = null
        private set
    var checkCode: String? = null
        private set
    val needsReview get() = storage.uncertain && session == null
    private val heartbeat = object : Runnable {
        override fun run() {
            val current = socket ?: return
            val now = SystemClock.elapsedRealtime()
            if (session?.expired() == true || !activity.check(now) { current.send("pulse") }) {
                end("连接超时", true)
                return
            }
            main.postDelayed(this, activity.delay(now, session != null))
        }
    }

    fun update(target: Connection?, device: String) {
        if (config == target && address == device && bluetooth.ready && socket != null) return
        stop()
        config = target
        address = device
        if (target != null && bluetooth.ready) start()
    }

    fun allowPairing() {
        if (socket != null || !bluetooth.ready) return
        pairingUntil = SystemClock.elapsedRealtime() + 120_000
        start()
    }

    fun approve(code: String) {
        val current = session ?: return
        runCatching { current.approve(code) }.onFailure { end("确认失败", false) }
    }

    fun forget() {
        stop()
        status(if (storage.forget()) "配对已解除" else "解除失败")
    }

    fun reviewed() {
        if (needsReview && storage.markUncertain(false)) start()
    }

    private fun status(text: String?) {
        if (message == text) return
        message = text
        changed()
    }

    private fun send(ws: WebSocket, frame: ByteArray): Boolean {
        if (ws !== socket || !ws.send(frame.toByteString())) return false
        activity.lastSent = SystemClock.elapsedRealtime()
        return true
    }

    private fun start() {
        val target = config ?: return
        if (!bluetooth.ready || address.isBlank() || socket != null) return
        if (storage.uncertain) return status("上次通信未确认，请核对")
        val binding = runCatching { storage.binding(target, address) }.getOrElse {
            return status("配对记录无法读取")
        }
        if (binding == null && pairingUntil <= SystemClock.elapsedRealtime()) return status(null)
        val url = target.endpoint.trimEnd('/').replaceFirst("https://", "wss://")
        val request = Request.Builder().url("$url/v1/sim/ws/bridge/watch")
            .header("Authorization", "Bearer ${target.simulator}").build()
        status("正在连接手机")
        val started = SystemClock.elapsedRealtime()
        activity = BridgeHeartbeat(started)
        socket = client.newWebSocket(request, object : WebSocketListener() {
            private fun dispatch(ws: WebSocket, block: () -> Unit) {
                main.post {
                    if (ws !== socket) return@post
                    activity.lastReceived = SystemClock.elapsedRealtime()
                    runCatching(block).onFailure { end("配对或会话校验失败", true) }
                }
            }

            override fun onMessage(ws: WebSocket, text: String) = dispatch(ws) {
                when (text) {
                    "waiting" -> status("等待手机")
                    "pulse" -> Unit
                    "joined" -> {
                        check(session == null)
                        if (binding == null) check(SystemClock.elapsedRealtime() < pairingUntil)
                        val conversation = BridgeConversation(
                            binding, checkNotNull(bluetooth.radio), checkNotNull(bluetooth.info),
                            System::currentTimeMillis, SystemClock::elapsedRealtime,
                            { send(ws, it) },
                            { checkCode = it; changed() },
                            { storage.bind(target, device = address, binding = it) },
                            storage::markUncertain,
                            { end("发送中断", true) }
                        )
                        session = conversation
                        check(send(ws, conversation.hello))
                        main.removeCallbacks(heartbeat)
                        main.postDelayed(heartbeat, activity.delay(activity.lastSent, true))
                        status("正在验证手机")
                    }
                    else -> error("未知服务器消息")
                }
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) = dispatch(ws) {
                val current = checkNotNull(session)
                current.receive(bytes.toByteArray())
                if (current.connected && ws === socket && message != "远程已连接") {
                    backoff = 1000
                    status("远程已连接")
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) = dispatch(ws) {
                ws.close(1000, null)
                end("手机已断开", true)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) = dispatch(ws) {
                val denied = response?.code == 403 || response?.code == 401
                end(if (denied) "令牌无效" else "远程连接中断", !denied)
            }
        })
        main.postDelayed(heartbeat, activity.delay(started, false))
        if (binding == null) {
            main.postDelayed({
                if (session == null) end("配对已超时", false)
            }, (pairingUntil - SystemClock.elapsedRealtime()).coerceAtLeast(1))
        }
    }

    private fun end(reason: String?, retry: Boolean) {
        main.removeCallbacksAndMessages(null)
        val previous = session
        session = null
        val active = socket
        socket = null
        active?.cancel()
        previous?.close()
        status(if (needsReview) "上次通信未确认，请核对" else reason)
        if (retry && !needsReview && bluetooth.ready) {
            main.postDelayed({ start() }, backoff)
            backoff = (backoff * 2).coerceAtMost(30000L)
        }
    }

    fun stop() {
        pairingUntil = 0
        end(null, false)
    }

    companion object {
        private val client = OkHttpClient.Builder().followRedirects(false).build()
    }
}
