package org.loopremote.watch

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.util.Base64
import org.loopremote.watch.RadioLink.Action
import org.loopremote.watch.RadioLink.Field

internal class RadioLinkTest : RadioLink.Port {
    private val link = RadioLink(this, { info = it }, { error = it })
    private var info: RadioLink.Info? = null
    private var error: String? = null
    private var timer: (() -> Unit)? = null
    private var now = 0L
    private val steps = mutableListOf<Triple<Field, Action, ByteArray>>()
    override fun supports(field: Field) = field != Field.ORANGE_TX
    override fun now() = now
    override fun schedule(ms: Long, callback: (() -> Unit)?) { timer = callback }
    override fun begin(field: Field, action: Action, value: ByteArray): Boolean {
        assertTrue(steps.isEmpty())
        steps.add(Triple(field, action, value))
        return true
    }

    private fun finish(field: Field, action: Action, value: ByteArray = byteArrayOf()) {
        val step = steps.removeAt(0)
        assertEquals(field, step.first)
        assertEquals(action, step.second)
        link.completed(field, action, value, true)
    }

    private fun received(data: ByteArray) {
        link.notified(Field.COUNT, byteArrayOf(1))
        finish(Field.DATA, Action.READ, data)
    }

    private fun connect(legacy: Boolean = false) {
        link.start()
        finish(Field.MTU, Action.WRITE)
        val ble = if (legacy) "ble_rfspy 1.0" else "ble_rfspy 3.1"
        finish(Field.BLE, Action.READ, ble.encodeToByteArray())
        finish(Field.COUNT, Action.SUBSCRIBE)
        finish(Field.TICK, Action.SUBSCRIBE)
        assertArrayEquals(byteArrayOf(1, 2), steps.single().third)
        assertNull(info)
        finish(Field.DATA, Action.WRITE)
        if (legacy) {
            received("subg_rfspy ".encodeToByteArray())
            assertNull(info)
            received("0.8".encodeToByteArray() + byteArrayOf(0))
        } else {
            received(byteArrayOf(0xdd.toByte()) + "subg_rfspy 2.2".encodeToByteArray())
        }
        assertEquals(legacy, info?.legacy)
        assertNull(error)
    }

    @Test fun responseBeforeWriteConfirmationIsSerialized() {
        connect()
        startSession()
        var result: ByteArray? = null
        link.request("radio", byteArrayOf(14), 2000, 1000) { result = it }
        link.notified(Field.COUNT, byteArrayOf(1))
        finish(Field.DATA, Action.WRITE)
        assertNull(result)
        val value = byteArrayOf(0xdd.toByte()) + ByteArray(16)
        finish(Field.DATA, Action.READ, value)
        assertArrayEquals(value, result)
        assertNull(timer)
    }

    @Test fun legacyFragmentsAndEmptySuccess() {
        connect(legacy = true)
        startSession()
        var done = false
        link.request("radio", byteArrayOf(8, 0, 1), 2000, 1000) { done = it?.isEmpty() == true }
        finish(Field.DATA, Action.WRITE)
        received(byteArrayOf(0))
        assertTrue(done)
    }

    @Test fun timeoutClosesChannelBeforeLateResponse() {
        connect()
        startSession()
        link.request("radio", byteArrayOf(14), 2000, 1000) { fail("late callback") }
        finish(Field.DATA, Action.WRITE)
        timer!!.invoke()
        assertNotNull(error)
        link.notified(Field.COUNT, byteArrayOf(1))
        link.request("radio", byteArrayOf(14), 2000, 1000) { assertNull(it) }
        assertTrue(steps.isEmpty())
    }

    @Test fun lateWriteCallbackCannotStartReadBeforeTimerFires() {
        connect()
        startSession()
        link.request("radio", byteArrayOf(14), 3000, 2000) { fail("超时回调") }
        link.notified(Field.COUNT, byteArrayOf(1))
        now = 3000
        finish(Field.DATA, Action.WRITE)
        assertNotNull(error)
        assertNull(timer)
        assertTrue(steps.isEmpty())
    }

    @Test fun lateReadCallbackCannotCompleteBeforeTimerFires() {
        connect()
        startSession()
        link.request("radio", byteArrayOf(14), 3000, 2000) { fail("超时回调") }
        finish(Field.DATA, Action.WRITE)
        link.notified(Field.COUNT, byteArrayOf(1))
        now = 3001
        finish(Field.DATA, Action.READ, byteArrayOf(0xdd.toByte()) + ByteArray(16))
        assertNotNull(error)
        assertNull(timer)
    }

    @Test fun interruptedListenerAndQueuedResultUseOneReadOnlyCommand() {
        connect()
        startSession()
        var result: ByteArray? = null
        link.request("radio", byteArrayOf(14), 3000, 2000) { result = it }
        finish(Field.DATA, Action.WRITE)
        link.notified(Field.COUNT, byteArrayOf(1))
        link.notified(Field.COUNT, byteArrayOf(2))
        finish(Field.DATA, Action.READ, byteArrayOf(0xbb.toByte()))
        assertNull(result)
        // 请求已在有效期内发出，等待回包只受该操作自身的超时限制。
        now = 2999
        val value = byteArrayOf(0xdd.toByte()) + ByteArray(16)
        finish(Field.DATA, Action.READ, value)
        assertArrayEquals(value, result)
        assertNull(error)
        assertNull(timer)
        assertTrue(steps.isEmpty())
    }

    @Test fun interruptionDoesNotExtendOriginalDeadline() {
        connect()
        startSession()
        link.request("radio", byteArrayOf(14), 3000, 2000) { fail("中断不应完成请求") }
        finish(Field.DATA, Action.WRITE)
        now = 2999
        received(byteArrayOf(0xbb.toByte()))
        assertNull(error)
        assertTrue(steps.isEmpty())
        now = 3000
        link.notified(Field.COUNT, byteArrayOf(2))
        assertNotNull(error)
        assertTrue(steps.isEmpty())
    }

    @Test fun legacyFragmentStartingWithInterruptionByteIsPreserved() {
        connect(legacy = true)
        startSession()
        var result: ByteArray? = null
        link.request("radio", byteArrayOf(3, 0, 0, 0, 3, 0x20), 3000, 2000) { result = it }
        finish(Field.DATA, Action.WRITE)
        received(byteArrayOf(0xbb.toByte()))
        received(byteArrayOf(1, 0x42, 0))
        assertArrayEquals(byteArrayOf(0xbb.toByte(), 1, 0x42), result)
        assertNull(error)
    }

    @Test fun idleAndForegroundRepliesAreNeverMixed() {
        connect()
        val events = mutableListOf<String>()
        link.event = { kind, _ -> events.add(kind) }
        link.request("idle", byteArrayOf(0), 2000, 1000) { assertNotNull(it) }
        finish(Field.DATA, Action.WRITE)
        var rssi = 0
        link.request("rssi", byteArrayOf(), 2000, 1000) { rssi = it!!.single().toInt() }
        received(byteArrayOf(0xdd.toByte(), 2, 1, 5))
        assertEquals(listOf("packet"), events)
        finish(Field.RSSI, Action.READ, byteArrayOf(-75))
        assertEquals(-75, rssi)
        link.endSession()
        finish(Field.DATA, Action.WRITE)
        received(byteArrayOf(0xaa.toByte()))
        assertTrue(steps.isEmpty())
    }

    @Test fun expiredQueuedOperationDoesNotStart() {
        connect()
        link.request("idle", byteArrayOf(0), 2000, 1000) { }
        finish(Field.DATA, Action.WRITE)
        var rejected = false
        link.request("radio", byteArrayOf(14), 2000, 1000) { rejected = it == null }
        now = 1001
        received(byteArrayOf(0xaa.toByte()))
        assertTrue(rejected)
        assertTrue(steps.none { it.third.contentEquals(byteArrayOf(1, 14)) })
    }

    @Test fun expiredQueuedBeginResumesOriginalListener() {
        connect()
        link.request("idle", byteArrayOf(1), 2000, 1000) { assertNotNull(it) }
        val original = steps.single().third.copyOf()
        finish(Field.DATA, Action.WRITE)
        var rejected = false
        link.request("begin", byteArrayOf(), 2000, 1000) { rejected = it == null }
        now = 1000
        received(byteArrayOf(0xaa.toByte()))
        assertTrue(rejected)
        assertArrayEquals(original, steps.single().third)
        finish(Field.DATA, Action.WRITE)
        assertNull(error)
    }

    @Test fun malformedAndUnsupportedRequestsCannotReachGatt() {
        connect()
        link.request("radio", byteArrayOf(14), 2000, 1000) { assertNull(it) }
        startSession()
        for (value in listOf(byteArrayOf(), byteArrayOf(7), byteArrayOf(5), ByteArray(221),
            byteArrayOf(4) + ByteArray(6), byteArrayOf(5) + ByteArray(12),
            byteArrayOf(6, 1, 1, 0), byteArrayOf(8, 1, 6), byteArrayOf(9, 1, 2))) {
            link.request("radio", value, 2000, 1000, { error("非法请求不应触发发送") }) { assertNull(it) }
        }
        link.request("dfu", byteArrayOf(1), 2000, 1000) { assertNull(it) }
        assertTrue(steps.isEmpty())
    }

    private fun startSession() {
        link.request("begin", byteArrayOf(), 2000, 1000) { assertNotNull(it) }
    }

    @Test fun storageFailureStopsTransmissionBeforeGatt() {
        connect()
        startSession()
        link.request("radio", byteArrayOf(4) + ByteArray(9), 2000, 1000, { false }) { fail("unexpected reply") }
        assertNotNull(error)
        assertTrue(steps.isEmpty())
    }

    @Test fun expiryWhileCommittingDoesNotTransmit() {
        connect()
        startSession()
        var rejected = false
        link.request("radio", byteArrayOf(4) + ByteArray(9), 2000, 1000, {
            now = 1001
            true
        }) { rejected = it == null }
        assertTrue(rejected)
        assertTrue(steps.isEmpty())
    }

    @Test fun noCrossSessionIdleResponseAfterClose() {
        connect()
        link.event = { _, _ -> fail("已关闭的会话收到旧监听包") }
        link.request("idle", byteArrayOf(0), 2000, 1000) {}
        finish(Field.DATA, Action.WRITE)
        link.request("begin", byteArrayOf(), 2000, 1000) { fail("已关闭的会话收到响应") }
        link.endSession()
        link.event = { _, _ -> fail("新会话收到旧监听包") }
        received(byteArrayOf(0xdd.toByte(), 1, 1, 1))
        assertTrue(steps.isEmpty())
        startSession()
        assertNull(error)
    }

    @Test fun oneIdlePauseCoversWholeSession() {
        connect()
        link.request("idle", byteArrayOf(0), 2000, 1000) {}
        finish(Field.DATA, Action.WRITE)
        startSession()
        received(byteArrayOf(0xaa.toByte()))
        repeat(4) {
            link.request("radio", byteArrayOf(14), 2000, 1000) { assertNotNull(it) }
            finish(Field.DATA, Action.WRITE)
            received(byteArrayOf(0xdd.toByte()) + ByteArray(16))
            assertTrue(steps.isEmpty())
        }
        link.request("end", byteArrayOf(), 2000, 1000) { assertNotNull(it) }
        assertEquals(3, steps.single().third[1].toInt())
    }

    private val responses = mutableListOf<ByteArray>()
    private var paired: Binding? = null
    private val prompts = mutableListOf<String>()
    private val uncertaintyWrites = mutableListOf<Boolean>()
    private val uncertain get() = uncertaintyWrites.lastOrNull() == true
    private var commitDelay = 0L
    private var onFailure: () -> Unit = { fail("unexpected failure") }
    private val phoneKey = LinkIdentity.create()
    private var phone = LinkCipher(phoneKey, watch = false)

    private fun newConversation(saved: Binding? = null) =
        BridgeConversation(saved, link, info!!, { now }, { now },
            { responses.add(it) }, { if (it != null) prompts.add(it) }, { paired = it },
            {
                uncertaintyWrites.add(it)
                if (it) now += commitDelay
                true
            }, onFailure)

    private fun begin(): BridgeConversation {
        connect()
        val conversation = newConversation()
        conversation.receive(phone.hello)
        assertEquals(prompts.single(), phone.accept(conversation.hello, null))
        conversation.receive(phone.seal("""{"kind":"accept","stamp":0}"""))
        assertFalse(conversation.connected)
        assertNull(paired)
        assertTrue(responses.isEmpty())
        return conversation
    }

    private fun authorize(): BridgeConversation {
        val session = begin()
        session.approve(prompts.single())
        expectReadyAndBegin(session)
        return session
    }

    private fun expectReadyAndBegin(session: BridgeConversation) {
        assertTrue(session.connected)
        val ready = JSONObject(phone.open(responses.single()))
        assertEquals("ready", ready.getString("kind"))
        assertEquals(paired!!.id, ready.getString("device"))
        responses.clear()
        session.receive(command(1, op = "begin"))
        expectReply(1, ok = true)
        session.receive(ack(1))
    }

    private fun command(
        id: Int,
        data: ByteArray = byteArrayOf(),
        stamp: Long = now,
        op: String = "radio",
        timeout: Long = 3000
    ): ByteArray {
        val request = JSONObject().put("kind", "request").put("stamp", stamp)
            .put("op", op).put("data", Base64.getEncoder().encodeToString(data))
            .put("id", id).put("timeout", timeout)
        return phone.seal(request.toString())
    }

    private fun ack(id: Int, stamp: Long = now) =
        phone.seal("""{"kind":"ack","id":$id,"stamp":$stamp}""")

    private fun expectReply(id: Int, ok: Boolean): JSONObject {
        val reply = JSONObject(phone.open(responses.single()))
        responses.clear()
        assertEquals("reply", reply.getString("kind"))
        assertEquals(id, reply.getInt("id"))
        assertEquals(ok, reply.getBoolean("ok"))
        return reply
    }

    @Test fun bothDevicesMustApproveBeforeRequests() {
        val session = begin()
        assertThrows(IllegalStateException::class.java) { session.approve("wrong") }
        assertThrows(IllegalStateException::class.java) { session.receive(command(1, byteArrayOf(14))) }
        assertTrue(steps.isEmpty())
    }

    @Test fun encryptedDeviceResponseAndExactAckRequired() {
        val session = authorize()
        session.receive(command(2, byteArrayOf(14)))
        assertTrue(responses.isEmpty())
        finish(Field.DATA, Action.WRITE)
        assertTrue(responses.isEmpty())
        val value = byteArrayOf(0xdd.toByte()) + ByteArray(16)
        received(value)
        val reply = expectReply(2, ok = true)
        assertArrayEquals(value, Base64.getDecoder().decode(reply.getString("data")))
        session.receive(ack(2))
        assertThrows(IllegalStateException::class.java) { session.receive(command(1, byteArrayOf(14))) }
        assertTrue(steps.isEmpty())
    }

    @Test fun elapsedTimeBelongsOnlyToTheCurrentRadioRequest() {
        val session = authorize()
        now = 500
        session.receive(command(2, op = "rssi"))
        now += 137
        finish(Field.RSSI, Action.READ, byteArrayOf(-55))
        assertEquals(137L, expectReply(2, ok = true).getLong("elapsedMs"))
        session.receive(ack(2))
        session.receive(command(3, stamp = now - 2000, op = "rssi"))
        assertFalse(expectReply(3, ok = false).has("elapsedMs"))
        assertTrue(steps.isEmpty())
        session.receive(ack(3))
        session.receive(command(4, op = "end"))
        assertEquals(0L, expectReply(4, ok = true).getLong("elapsedMs"))
    }

    @Test fun slowReadDoesNotReviveExpiredConversation() {
        var failures = 0
        onFailure = { failures++ }
        val session = authorize()
        session.receive(command(2, byteArrayOf(14), timeout = 30000))
        finish(Field.DATA, Action.WRITE)
        now = 20000
        received(byteArrayOf(0xdd.toByte()) + ByteArray(16))
        assertFalse(session.connected)
        assertTrue(session.expired())
        assertEquals(1, failures)
        assertTrue(responses.isEmpty())
        assertTrue(uncertaintyWrites.isEmpty())
        assertNull(error)
    }

    @Test fun queuedReadCannotStartAfterConversationExpires() {
        var failures = 0
        onFailure = { failures++ }
        val session = authorize()
        session.receive(command(2, op = "end"))
        expectReply(2, ok = true)
        session.receive(ack(2))
        session.receive(command(3, byteArrayOf(0), op = "idle"))
        expectReply(3, ok = true)
        session.receive(ack(3))
        // 连续的空闲接收不会续期，最后一次等待期间会话先到期。
        repeat(9) {
            finish(Field.DATA, Action.WRITE)
            now += 2000
            received(byteArrayOf(0xaa.toByte()))
        }
        finish(Field.DATA, Action.WRITE)
        now = 19000
        session.receive(command(4, op = "rssi"))
        now = 20000
        received(byteArrayOf(0xaa.toByte()))
        assertFalse(session.connected)
        assertEquals(1, failures)
        assertTrue(steps.isEmpty())
        assertTrue(responses.isEmpty())
        assertNull(error)
    }

    @Test fun pairedReconnectAndTransmissionDoNotPromptAgain() {
        authorize().close()
        val watchKey = phone.peer
        val saved = paired!!
        phone = LinkCipher(phoneKey, watch = false)
        val session = newConversation(saved)
        session.receive(phone.hello)
        phone.accept(session.hello, watchKey)
        session.receive(phone.seal("""{"kind":"accept","stamp":0}"""))
        expectReadyAndBegin(session)
        session.receive(command(2, byteArrayOf(4) + ByteArray(9)))
        assertTrue(uncertain)
        finish(Field.DATA, Action.WRITE)
        received(byteArrayOf(0xdd.toByte()))
        expectReply(2, ok = true)
        session.receive(ack(2))
        assertFalse(uncertain)
        assertEquals(saved.id, paired?.id)
        assertEquals(1, prompts.size)
    }

    @Test fun staleRequestsRejectedBeforeWriting() {
        val session = authorize()
        for ((id, stamp) in listOf(2 to -2000L, 3 to -3000L, 4 to 2001L)) {
            session.receive(command(id, byteArrayOf(4) + ByteArray(9), stamp))
            expectReply(id, ok = false)
            assertTrue(steps.isEmpty())
            assertTrue(uncertaintyWrites.isEmpty())
            assertEquals(1, prompts.size)
            session.receive(ack(id))
        }
        for ((id, stamp) in listOf(5 to -1999L, 6 to 2000L)) {
            session.receive(command(id, byteArrayOf(14), stamp))
            finish(Field.DATA, Action.WRITE)
            received(byteArrayOf(0xdd.toByte()) + ByteArray(16))
            expectReply(id, ok = true)
            session.receive(ack(id))
        }
    }

    @Test fun expiredEndReleasesSessionForNextBegin() {
        val session = authorize()
        session.receive(command(2, stamp = -2000, op = "end"))
        expectReply(2, ok = false)
        session.receive(ack(2))
        session.receive(command(3, op = "begin"))
        expectReply(3, ok = true)
        assertTrue(steps.isEmpty())
        assertTrue(uncertaintyWrites.isEmpty())
    }

    @Test fun expiryDuringCommitClearsInterlockBeforeAck() {
        val session = authorize()
        commitDelay = 2000
        session.receive(command(2, byteArrayOf(4) + ByteArray(9)))
        expectReply(2, ok = false)
        assertTrue(steps.isEmpty())
        assertEquals(listOf(true, false), uncertaintyWrites)
        session.receive(ack(2))
        assertEquals(listOf(true, false), uncertaintyWrites)
    }

    @Test fun receiptClearsInterlockOnlyForThisOperation() {
        val session = authorize()
        session.receive(command(2, byteArrayOf(4) + ByteArray(9)))
        assertTrue(uncertain)
        finish(Field.DATA, Action.WRITE)
        received(byteArrayOf(0xdd.toByte()))
        expectReply(2, ok = true)
        assertThrows(IllegalStateException::class.java) { session.receive(ack(3)) }
        assertTrue(uncertain)
        session.receive(ack(2, -2001))
        assertTrue(responses.isEmpty())
        assertTrue(uncertain)
        session.receive(ack(2))
        assertFalse(uncertain)
        session.receive(command(3, op = "end"))
        expectReply(3, ok = true)
    }

    @Test fun missingReceiptKeepsInterlock() {
        val session = authorize()
        session.receive(command(2, byteArrayOf(4) + ByteArray(9)))
        assertTrue(uncertain)
        finish(Field.DATA, Action.WRITE)
        received(byteArrayOf(0xdd.toByte()))
        assertTrue(uncertain)
        now = 5001
        assertTrue(session.expired())
        session.close()
        assertTrue(uncertain)
        assertTrue(steps.isEmpty())
    }
}
