package org.loopremote.watch

import org.json.JSONObject
import java.util.Base64
import java.util.UUID

internal class Binding(val identity: LinkIdentity, val phone: String, val id: String)

// 这里的确认只表示对端已经收到了设备返回的原始响应。泵协议仍由 iOS 的原有会话解析。
internal class BridgeConversation(
    private val saved: Binding?,
    private val radio: RadioLink,
    private val info: RadioLink.Info,
    private val clock: () -> Long,
    private val monotonic: () -> Long,
    private val send: (ByteArray) -> Boolean,
    private val prompt: (String?) -> Unit,
    private val persist: (Binding) -> Unit,
    private val markUncertain: (Boolean) -> Boolean,
    private val failed: () -> Unit
) {
    private val identity = saved?.identity ?: LinkIdentity.create()
    private val cipher = LinkCipher(identity)
    val hello get() = cipher.hello
    private var code: String? = null
    private var exchanged = false
    private var approved = saved != null
    private var phoneApproved = false
    private var closed = false
    val connected get() = approved && phoneApproved && !closed
    private var nextID = 1L
    private var pending = false
    private var awaitingAck = false
    private var transmitting = false
    private var deadline = monotonic() + if (approved) 12_000 else 90_000
    private val freshnessMs = 2_000L

    fun expired() = monotonic() >= deadline

    fun receive(frame: ByteArray) {
        check(!closed && !expired())
        if (!exchanged) {
            val check = cipher.accept(frame, saved?.phone)
            exchanged = true
            if (!approved) {
                code = check
                prompt(check)
            }
            return
        }
        val message = JSONObject(cipher.open(frame))
        val kind = message.getString("kind")
        val received = monotonic()
        val now = clock()
        val stamp = message.getLong("stamp")
        val expired = stamp <= now - freshnessMs || stamp > now + freshnessMs
        // 过期心跳不能续期，过期回执不能清除未确认状态。
        if (expired && kind != "request") return
        when (kind) {
            "accept" -> {
                check(!phoneApproved)
                phoneApproved = true
                if (approved) connected()
            }
            "ping" -> {
                check(approved && phoneApproved)
                if (!awaitingAck) deadline = monotonic() + 20_000
                emit(JSONObject().put("kind", "pong"))
            }
            "ack" -> {
                check(awaitingAck && message.getLong("id") == nextID)
                if (transmitting) check(markUncertain(false))
                transmitting = false
                awaitingAck = false
                nextID++
                deadline = monotonic() + 20_000
            }
            "request" -> {
                check(connected && !pending && !awaitingAck)
                check(message.getLong("id") == nextID)
                // 丢弃过期负载，回送明确的未执行结果，避免手机把超时误判为结果未知。
                val op = message.getString("op")
                if (expired) {
                    reply(null)
                    return radio.discardExpired(op)
                }
                val bytes = Base64.getDecoder().decode(message.getString("data"))
                val timeout = message.getLong("timeout")
                require(timeout in 1..120000 && bytes.size <= 220)
                val validUntil = minOf(deadline, received + freshnessMs - (now - stamp).coerceAtLeast(0))
                pending = true
                // 用本次回调捕获起点，包含蓝牙排队时间。提前拒绝的请求没有耗时字段。
                val started = monotonic()
                radio.request(op, bytes, timeout, validUntil, beforeTransmit = {
                    transmitting = true
                    markUncertain(true)
                }, done = { reply(it, monotonic() - started) })
            }
            else -> error("未知的会话消息")
        }
    }

    // 心跳检查可能晚于蓝牙回调，不能用迟到的回复续期或清除未确认状态。
    private fun canRespond(): Boolean {
        if (closed) return false
        if (!expired()) return true
        close()
        failed()
        return false
    }

    private fun reply(result: ByteArray?, elapsedMs: Long? = null) {
        if (!canRespond()) return
        pending = false
        // 只有尚未写入设备的拒绝才返回 null。写入后失联会关闭会话并保留标记。
        if (result == null && transmitting) {
            if (!markUncertain(false)) return failed()
            transmitting = false
        }
        awaitingAck = true
        deadline = monotonic() + 5000
        val reply = JSONObject().put("kind", "reply").put("id", nextID).put("ok", result != null)
        if (result != null) reply.put("data", Base64.getEncoder().encodeToString(result))
        if (elapsedMs != null) reply.put("elapsedMs", elapsedMs)
        emit(reply)
    }

    fun approve(displayed: String) {
        check(!closed && !expired() && displayed == code && !approved)
        approved = true
        code = null
        prompt(null)
        if (phoneApproved) connected()
    }

    private fun connected() {
        val binding = saved ?: Binding(identity, cipher.peer, UUID.randomUUID().toString()).also(persist)
        deadline = monotonic() + 20_000
        radio.event = { name, data ->
            emit(JSONObject().put("kind", "event").put("op", name)
                .put("data", Base64.getEncoder().encodeToString(data)))
        }
        emit(JSONObject().put("kind", "ready").put("device", binding.id)
            .put("ble", info.ble).put("radio", info.radio).put("orange", info.orange))
    }

    private fun emit(message: JSONObject) {
        if (!canRespond()) return
        if (!runCatching { send(cipher.seal(message.put("stamp", clock()).toString())) }.getOrDefault(false)) {
            failed()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        prompt(null)
        radio.endSession()
    }
}
