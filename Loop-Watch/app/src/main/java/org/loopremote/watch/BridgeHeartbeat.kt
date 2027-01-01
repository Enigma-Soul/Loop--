package org.loopremote.watch

// 中继把任意上行帧当作保活。只在空闲时补发 pulse，不能用自己的发送延长接收期限。
internal class BridgeHeartbeat(started: Long) {
    var lastReceived = started
    var lastSent = started

    fun check(now: Long, pulse: () -> Boolean): Boolean {
        if (now - lastReceived >= 30_000) return false
        if (now - lastSent < 15_000) return true
        if (!pulse()) return false
        lastSent = now
        return true
    }

    // 等手机时不需要每五秒轮询。进入配对后恢复原来的会话过期检查频率。
    fun delay(now: Long, hasPeer: Boolean): Long =
        minOf(if (hasPeer) 5_000L else 15_000L, lastReceived + 30_000 - now)
}
