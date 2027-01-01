package org.loopremote.watch

import org.junit.Assert.*
import org.junit.Test

internal class BridgeHeartbeatTest {
    private val heartbeat = BridgeHeartbeat(0)
    private var pulses = 0
    private fun check(now: Long) = heartbeat.check(now) { pulses++; true }

    @Test fun phoneTrafficNeedsNoExtraPulsesForAnHour() {
        var now = 0L
        repeat(720) {
            now += heartbeat.delay(now, hasPeer = true)
            // 先执行看门狗，再收到新心跳，覆盖回调交错的情况。
            assertTrue(check(now))
            heartbeat.lastReceived = now
            heartbeat.lastSent = now
        }
        assertEquals(3_600_000L, now)
        assertEquals(0, pulses)
    }

    @Test fun waitingForPhoneUsesFourPulsesPerMinute() {
        var now = 0L
        repeat(240) {
            now += heartbeat.delay(now, hasPeer = false)
            heartbeat.lastReceived = now / 10_000 * 10_000
            assertTrue(check(now))
        }
        assertEquals(3_600_000L, now)
        assertEquals(240, pulses)
        assertEquals(5_000L, heartbeat.delay(now, hasPeer = true))
    }

    @Test fun inboundTrafficDoesNotSuppressIdlePulse() {
        heartbeat.lastSent = 5_000
        heartbeat.lastReceived = 19_999
        assertTrue(check(19_999))
        assertEquals(0, pulses)
        assertTrue(check(20_000))
        assertEquals(1, pulses)
        assertTrue(check(20_001))
        assertEquals(1, pulses)
    }

    @Test fun waitingNeverPostponesInboundExpiry() {
        heartbeat.lastReceived = 1_000
        assertTrue(check(15_000))
        assertTrue(check(30_000))
        assertEquals(1_000L, heartbeat.delay(30_000, hasPeer = false))
        assertFalse(check(31_000))
        assertEquals(2, pulses)
    }

    @Test fun failedPulseAndSleepPastDeadlineStopTheConnection() {
        assertFalse(heartbeat.check(15_000) { false })
        assertEquals(0L, heartbeat.lastSent)
        heartbeat.lastSent = 29_000
        assertFalse(check(40_000))
        assertEquals(0, pulses)
    }
}
