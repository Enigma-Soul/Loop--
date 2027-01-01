package org.loopremote.watch

// 主线程上每次只发起一个 GATT 操作。设备没有事务编号，超时后必须丢弃这条连接。
internal class RadioLink(
    private val port: Port,
    private val ready: (Info) -> Unit,
    private val failure: (String) -> Unit
) {
    data class Info(val ble: String, val radio: String, val orange: Boolean, val legacy: Boolean)
    enum class Field { MTU, BLE, COUNT, DATA, TICK, NAME, LED, BATTERY, RSSI, ORANGE_RX, ORANGE_TX }
    enum class Action { READ, WRITE, SUBSCRIBE }
    interface Port {
        fun supports(field: Field): Boolean
        fun begin(field: Field, action: Action, value: ByteArray): Boolean
        fun schedule(ms: Long, callback: (() -> Unit)?)
        fun now(): Long
    }

    private var current: Pair<Field, Action>? = null
    private var complete: ((ByteArray) -> Unit)? = null
    private var radioResult: ((ByteArray) -> Unit)? = null
    private var buffered = byteArrayOf()
    private var notifications = 0
    private var closed = false
    private var operationDeadline: Long? = null
    private var idleChannel: Byte? = null
    private var listening = false
    private var inSession = false
    private var tick = false
    private var pending: (() -> Unit)? = null
    private var legacy = false
    private var radioV2 = false
    private var configured = false
    var event: ((String, ByteArray) -> Unit)? = null

    fun start() {
        arm(12000)
        step(Field.MTU, Action.WRITE) {
            step(Field.BLE) firmware@{ bytes ->
                val version = bytes.decodeToString().trimEnd('\u0000')
                val major = version.removePrefix("ble_rfspy ").substringBefore('.').toIntOrNull()
                if (!version.startsWith("ble_rfspy ") || major == null || major < 1) {
                    return@firmware fail("无法识别蓝牙固件")
                }
                legacy = major < 2
                val fields = listOf(Field.COUNT, Field.TICK, Field.ORANGE_TX).filter(port::supports)
                subscribe(fields) {
                    radio(byteArrayOf(2)) { response ->
                        val versionData = if (legacy) response else response.drop(1).toByteArray()
                        val radio = versionData.decodeToString().trimEnd('\u0000')
                        val radioMajor = radio.removePrefix("subg_rfspy ").substringBefore('.').toIntOrNull()
                        if ((!legacy && response.firstOrNull() != 0xdd.toByte()) ||
                            !radio.startsWith("subg_rfspy ") || radioMajor == null || radioMajor < 0
                        ) {
                            fail("无法识别无线固件")
                        } else {
                            radioV2 = radioMajor >= 2
                            configured = true
                            disarm()
                            ready(Info(version, radio, port.supports(Field.ORANGE_RX) &&
                                port.supports(Field.ORANGE_TX), legacy))
                        }
                    }
                }
            }
        }
    }

    private fun subscribe(fields: List<Field>, done: () -> Unit) {
        if (fields.isEmpty()) return done()
        step(fields.first(), Action.SUBSCRIBE) { subscribe(fields.drop(1), done) }
    }

    private fun arm(ms: Long) {
        operationDeadline = port.now() + ms
        port.schedule(ms, ::timeout)
    }

    private fun disarm() {
        operationDeadline = null
        port.schedule(0, null)
    }

    private fun timeout() = fail("设备响应超时，正在重建连接")

    // 手表休眠时 Handler 会延后触发。按经过时间检查整次操作，不给每个分片重新计时。
    private fun active(): Boolean {
        if (closed) return false
        val deadline = operationDeadline ?: return true
        if (port.now() < deadline) return true
        timeout()
        return false
    }

    private fun step(
        field: Field,
        action: Action = Action.READ,
        value: ByteArray = byteArrayOf(),
        next: (ByteArray) -> Unit
    ) {
        if (!active()) return
        if (current != null) return fail("蓝牙操作重叠")
        current = field to action
        complete = next
        if (!port.begin(field, action, value)) fail("无法发起蓝牙操作")
    }

    fun completed(field: Field, action: Action, data: ByteArray, ok: Boolean) {
        if (!active()) return
        if (!ok || current != (field to action)) return fail("蓝牙操作失败或响应错位")
        val next = complete
        complete = null
        current = null
        next?.invoke(data)
    }

    fun notified(field: Field, data: ByteArray) {
        if (!active()) return
        when (field) {
            Field.COUNT -> {
                if (radioResult == null || ++notifications > 16) return fail("意外的无线响应")
                drain()
            }
            Field.TICK -> if (tick) event?.invoke("tick", byteArrayOf())
            Field.ORANGE_TX -> if (data.size in 1..220) event?.invoke("orange", data)
            else -> Unit
        }
    }

    private fun radio(data: ByteArray, done: (ByteArray) -> Unit) {
        if (radioResult != null) return fail("无线会话未结束")
        radioResult = done
        buffered = byteArrayOf()
        step(Field.DATA, Action.WRITE, byteArrayOf(data.size.toByte()) + data) { drain() }
    }

    // 响应计数通知可能早于写回调。等待写完成后再串行读，禁止把上一次的包交给下一条命令。
    private fun drain() {
        if (notifications == 0 || current != null) return
        notifications--
        step(Field.DATA) { chunk ->
            // 新版固件可能先通知上次监听被打断。继续读本次回复，不重发也不延长超时。
            if (!legacy && chunk.singleOrNull() == 0xbb.toByte()) return@step drain()
            buffered += chunk
            if (buffered.size > 512 || chunk.isEmpty()) return@step fail("无线响应长度异常")
            if (legacy && !buffered.contains(0)) return@step drain()
            if (notifications != 0 || (legacy && buffered.indexOf(0) != buffered.lastIndex)) {
                return@step fail("无线响应边界异常")
            }
            val result = radioResult ?: return@step fail("缺少无线会话")
            val data = if (legacy) buffered.copyOf(buffered.size - 1) else buffered
            radioResult = null
            result(data)
        }
    }

    fun discardExpired(op: String) {
        // 结束帧过期时放弃本地独占状态，避免心跳仍在但后续会话一直被拒绝。
        if (op == "end") inSession = false
        listen()
    }

    fun request(
        op: String,
        data: ByteArray,
        timeout: Long,
        validUntil: Long,
        beforeTransmit: () -> Boolean = { false },
        done: (ByteArray?) -> Unit
    ) {
        if (closed || !configured || pending != null || (!listening && (current != null || radioResult != null))) {
            return done(null)
        }
        if (port.now() >= validUntil || timeout !in 1..120000) {
            done(null)
            return discardExpired(op)
        }
        if (listening) {
            pending = { request(op, data, timeout, validUntil, beforeTransmit, done) }
            return
        }
        fun finish(result: ByteArray?) {
            disarm()
            done(result)
            listen()
        }
        fun access(field: Field, action: Action = Action.READ) {
            if (!port.supports(field)) return finish(null)
            step(field, action, data) { finish(it) }
        }
        arm(timeout)
        when {
            op == "begin" && data.isEmpty() && !inSession -> {
                inSession = true
                finish(byteArrayOf())
            }
            op == "end" && data.isEmpty() && inSession -> {
                inSession = false
                finish(byteArrayOf())
            }
            op == "radio" && inSession && permitted(data) -> {
                // 只在真正准备发送时设置持久标记。落盘期间也可能超过请求有效期。
                if (data[0].toInt() in 4..5 && !beforeTransmit()) return fail("无法保存通信状态")
                if (port.now() >= validUntil) return finish(null)
                radio(data) { finish(it) }
            }
            op == "battery" && data.isEmpty() -> access(Field.BATTERY)
            op == "rssi" && data.isEmpty() -> access(Field.RSSI)
            op == "readLED" && data.isEmpty() -> access(Field.LED)
            op == "led" && data.size == 1 && data[0].toInt() in 0..2 -> access(Field.LED, Action.WRITE)
            op == "name" && data.size in 1..20 -> access(Field.NAME, Action.WRITE)
            op == "orange" && validOrange(data) -> access(Field.ORANGE_RX, Action.WRITE)
            op == "tick" && data.size == 1 && data[0].toInt() in 0..1 -> {
                tick = data[0].toInt() == 1
                finish(if (port.supports(Field.TICK)) byteArrayOf() else null)
            }
            op == "idle" && data.size <= 1 -> {
                idleChannel = data.firstOrNull()
                finish(byteArrayOf())
            }
            else -> finish(null)
        }
    }

    // 只接受设备库使用的指令和长度，禁止固件升级、自定义特征和复位。
    private fun permitted(bytes: ByteArray): Boolean {
        if (bytes.size !in 1..220) return false
        return when (bytes[0].toInt()) {
            2, 13, 14 -> bytes.size == 1
            3 -> bytes.size == 6
            4 -> bytes.size >= (if (radioV2) 8 else 5)
            5 -> bytes.size >= (if (radioV2) 14 else 11)
            6 -> if (radioV2) bytes.size == 3 else bytes.size == 4 && bytes[3].toInt() == 0
            8 -> bytes.size == 3 && bytes[1].toInt() in 0..1 && bytes[2].toInt() in 0..2
            9 -> bytes.size == 2 || (bytes.size == 3 && bytes[1] == bytes[2])
            11 -> bytes.size == 2 && bytes[1].toInt() in 0..2
            12 -> bytes.size == 3
            else -> false
        }
    }

    private fun validOrange(bytes: ByteArray): Boolean = when (bytes.firstOrNull()?.toInt()?.and(255)) {
        0xaa, 0xcc -> bytes.size == 1
        0xbb -> bytes.size == 2 && bytes[1].toInt() in listOf(1, 2, 3, 4, 5, 9)
        0xdd -> (bytes.size == 2 && bytes[1].toInt() in listOf(1, 3, 4)) ||
            (bytes.size == 4 && bytes[1].toInt() == 2 && bytes.drop(2).all { it.toInt() in 0..1 })
        else -> false
    }

    private fun listen() {
        val channel = idleChannel ?: return
        if (closed || inSession || listening || current != null || radioResult != null) return
        // 限时接收窗口避免打断已有命令，也不把异步数据误认为前台回复。
        val receiver = event
        listening = true
        arm(3000)
        radio(byteArrayOf(3, channel, 0, 0, 3, 0x20)) { packet ->
            disarm()
            listening = false
            if (receiver === event && packet.size >= 3 && (legacy || packet.first() == 0xdd.toByte())) {
                receiver?.invoke("packet", packet)
            }
            val next = pending
            pending = null
            if (next != null) next() else listen()
        }
    }

    fun endSession() {
        inSession = false
        idleChannel = null
        pending = null
        tick = false
        event = null
        if (!listening && (current != null || radioResult != null)) fail("远程操作中断，重新连接设备")
    }

    fun close() {
        closed = true
        event = null
        complete = null
        radioResult = null
        pending = null
        disarm()
    }

    private fun fail(reason: String) {
        if (closed) return
        close()
        failure(reason)
    }
}
