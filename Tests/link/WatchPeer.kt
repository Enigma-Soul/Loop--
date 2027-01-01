package org.loopremote.watch

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.system.exitProcess
import org.loopremote.watch.RadioLink.Action
import org.loopremote.watch.RadioLink.Field

private fun client(root: File): HttpClient {
    val ca = root.resolve("ca.pem").inputStream().use {
        CertificateFactory.getInstance("X.509").generateCertificate(it)
    }
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("local-test", ca)
    }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
    val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
    return HttpClient.newBuilder().sslContext(tls).proxy(HttpClient.Builder.NO_PROXY)
        .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build()
}

private class Socket(client: HttpClient, uri: URI, token: String) : WebSocket.Listener, AutoCloseable {
    private val frames = ArrayBlockingQueue<Any>(16)
    private val text = StringBuilder()
    private val bytes = ByteBuffer.allocate(2048)
    private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
    private val ws = client.newWebSocketBuilder().header("Authorization", "Bearer $token")
        .connectTimeout(Duration.ofSeconds(5)).buildAsync(uri, this).get(8, TimeUnit.SECONDS)

    override fun onText(ws: WebSocket, part: CharSequence, last: Boolean): CompletionStage<*>? {
        check(text.length + part.length <= 32)
        text.append(part)
        if (last) {
            frames.add(text.toString())
            text.clear()
        }
        ws.request(1)
        return null
    }

    override fun onBinary(ws: WebSocket, part: ByteBuffer, last: Boolean): CompletionStage<*>? {
        bytes.put(part)
        if (last) {
            frames.add(bytes.array().copyOf(bytes.position()))
            bytes.clear()
        }
        ws.request(1)
        return null
    }

    override fun onClose(ws: WebSocket, status: Int, reason: String): CompletionStage<*>? {
        frames.add(status)
        return null
    }

    override fun onError(ws: WebSocket, error: Throwable) { frames.offer(error) }
    override fun close() = ws.abort()

    fun send(frame: ByteArray) {
        ws.sendBinary(ByteBuffer.wrap(frame), true).get(3, TimeUnit.SECONDS)
    }

    fun next(): Any {
        while (true) {
            val wait = minOf(deadline - System.nanoTime(), TimeUnit.SECONDS.toNanos(15))
            check(wait > 0)
            when (val event = frames.poll(wait, TimeUnit.NANOSECONDS)) {
                null -> error("等待中继超时")
                is Throwable -> throw event
                "waiting" -> continue
                "pulse" -> ws.sendText("pulse", true).get(3, TimeUnit.SECONDS)
                else -> return event
            }
        }
    }
}

private class Sim : RadioLink.Port {
    var battery = 0
    var rssi = 0
    var writes = 0
    var uncertain = false
        private set
    lateinit var info: RadioLink.Info
    val radio = RadioLink(this, { info = it }, { error(it) })
    private val callbacks = ArrayDeque<() -> Unit>()
    private var reply = byteArrayOf()
    override fun now() = System.nanoTime() / 1_000_000
    override fun supports(field: Field) = field !in setOf(Field.LED, Field.NAME, Field.ORANGE_RX, Field.ORANGE_TX)
    override fun schedule(ms: Long, callback: (() -> Unit)?) {}

    fun markUncertain(value: Boolean): Boolean {
        check(value != uncertain)
        uncertain = value
        return true
    }

    // 此进程没有 Android 蓝牙实现。只接受测试约定的单字节样本，在内存中回送。
    private fun echo(frame: ByteArray): ByteArray {
        val twoWay = frame[1].toInt() == 5
        check(uncertain && frame.size == (if (twoWay) 15 else 9) && frame.last() == 0x42.toByte())
        check(writes < 3 && twoWay == (writes == 1))
        writes++
        return if (twoWay) byteArrayOf(50, 1, frame.last()) else byteArrayOf()
    }

    override fun begin(field: Field, action: Action, value: ByteArray): Boolean {
        callbacks.add {
            val result = when (field) {
                Field.MTU, Field.COUNT, Field.TICK -> byteArrayOf()
                Field.BLE -> "ble_rfspy 3.1".encodeToByteArray()
                Field.BATTERY -> {
                    check(action == Action.READ && ++battery <= 2)
                    byteArrayOf(76)
                }
                Field.RSSI -> {
                    check(action == Action.READ && ++rssi <= 3)
                    byteArrayOf(-48)
                }
                Field.DATA -> if (action == Action.READ) reply else {
                    check(action == Action.WRITE && value[0].toInt() == value.size - 1)
                    reply = byteArrayOf(0xdd.toByte()) + when (value[1].toInt()) {
                        2 -> "subg_rfspy 2.3".encodeToByteArray()
                        // 只给内存统计查询加入已知延迟，验证手机能单独统计手表端耗时。
                        14 -> {
                            Thread.sleep(80)
                            ByteArray(16)
                        }
                        9 -> byteArrayOf(7)
                        3 -> byteArrayOf(50, 1, 0x42)
                        4, 5 -> echo(value)
                        else -> error("模拟端口拒绝未定义操作")
                    }
                    byteArrayOf()
                }
                else -> error("不支持的模拟端口")
            }
            radio.completed(field, action, result, true)
            // 电量回包之后另发独立通知，检查两种消息不会相互占用。
            if (field == Field.BATTERY) radio.notified(Field.TICK, byteArrayOf())
            if (field == Field.DATA && action == Action.WRITE) radio.notified(Field.COUNT, byteArrayOf(1))
        }
        return true
    }

    fun pump() {
        repeat(32) { (callbacks.removeFirstOrNull() ?: return).invoke() }
        error("模拟回调超出预期")
    }
}

private fun confirm(root: File, code: String) {
    val file = root.resolve("watch-code.tmp")
    file.writeText(code)
    check(file.renameTo(root.resolve("watch-code")))
    val phone = root.resolve("phone-code")
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (phone.length() < code.length) {
        check(System.nanoTime() < deadline)
        Thread.sleep(20)
    }
    check(phone.readText().trim() == code)
}

private fun runTest(root: File, port: Int) {
    require(port in 1..65535)
    val uri = URI("wss://127.0.0.1:$port/v1/sim/ws/bridge/watch")
    val client = client(root)
    val token = root.resolve("token").readText().trim()
    val sim = Sim()
    sim.radio.start()
    sim.pump()
    var binding: Binding? = null
    repeat(2) { round ->
        check(!sim.uncertain)
        Socket(client, uri, token).use { socket ->
            check(socket.next() == "joined")
            var code: String? = null
            var cut = false
            var delayed = false
            val session = BridgeConversation(binding, sim.radio, sim.info, System::currentTimeMillis, sim::now,
                send = { data ->
                    // 分别在读取和模拟写入已完成、手机尚未收到回复时断开。
                    if ((round == 0 && sim.rssi == 2) || (round == 1 && sim.writes == 3)) {
                        cut = true
                        socket.close()
                    } else socket.send(data)
                    true
                },
                prompt = { code = it },
                persist = { check(round == 0 && binding == null); binding = it },
                markUncertain = sim::markUncertain,
                failed = { error("手表发送失败") })
            try {
                socket.send(session.hello)
                while (!cut) {
                    val event = socket.next()
                    if (event == WebSocket.NORMAL_CLOSURE) break
                    // 手机首个请求读取电量。让它在接收队列中超过两秒，保持密文和两端时钟不变。
                    val hold = round == 0 && session.connected && !delayed
                    if (hold) {
                        delayed = true
                        Thread.sleep(2200)
                    }
                    session.receive(event as ByteArray)
                    code?.let {
                        check(round == 0 && binding == null)
                        confirm(root, it)
                        session.approve(it)
                    }
                    sim.pump()
                    if (hold) check(sim.battery == 0 && sim.writes == 0)
                }
                check(session.connected && binding != null && cut)
                check(delayed == (round == 0))
                check(sim.battery == round + 1 && sim.rssi == round + 2)
                check(sim.writes == round + 2)
            } finally {
                session.close()
            }
            check(sim.uncertain == (round == 1))
        }
    }
    println("手表通过，一次配对，两次会话，过期请求未到达蓝牙，模拟写入 3 次，读写各丢失 1 次回复，无重放，最后一次未确认状态保留")
}

fun main(args: Array<String>) {
    try {
        runTest(File(args[0]), args[1].toInt())
    } catch (failure: Exception) {
        val line = failure.stackTrace.firstOrNull { it.fileName == "WatchPeer.kt" }?.lineNumber
        System.err.println("Watch failed (${failure.javaClass.simpleName} at WatchPeer.kt:$line)")
        exitProcess(1)
    }
}
