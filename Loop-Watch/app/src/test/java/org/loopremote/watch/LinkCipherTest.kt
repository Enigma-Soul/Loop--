package org.loopremote.watch

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import javax.crypto.AEADBadTagException

class LinkCipherTest {
    private val phoneKey = LinkIdentity.create()
    private val watchKey = LinkIdentity.create()

    @Test fun deviceIdentitySurvivesRestartAndRejectsSubstitution() {
        val phone = LinkCipher(phoneKey, watch = false)
        val watch = LinkCipher(watchKey)
        assertEquals(watch.accept(phone.hello, null), phone.accept(watch.hello, null))
        val restored = LinkIdentity.load(watchKey.privateKey, phone.peer)
        val again = LinkCipher(restored)
        val nextPhone = LinkCipher(phoneKey, watch = false)
        assertEquals(again.accept(nextPhone.hello, watch.peer), nextPhone.accept(again.hello, phone.peer))
        assertEquals("hello", again.open(nextPhone.seal("hello")))
        assertThrows(IllegalArgumentException::class.java) {
            LinkCipher(watchKey).accept(LinkCipher(LinkIdentity.create()).hello, watch.peer)
        }
        assertThrows(IllegalArgumentException::class.java) { LinkCipher(watchKey).accept(watch.hello, null) }
        assertEquals(Base64.getEncoder().encodeToString(phoneKey.publicKey), watch.peer)
    }

    @Test fun onlyNextFrameInDirectionAndCurrentSessionOpens() {
        val phone = LinkCipher(phoneKey, watch = false)
        val watch = LinkCipher(watchKey)
        phone.accept(watch.hello, null)
        watch.accept(phone.hello, null)
        val first = phone.seal("one")
        val second = phone.seal("two")
        val corrupt = first.clone()
        corrupt[14] = (corrupt[14].toInt() xor 1).toByte()
        for ((receiver, frame) in listOf(phone to first, watch to corrupt, watch to second)) {
            assertThrows(AEADBadTagException::class.java) { receiver.open(frame) }
        }
        assertEquals("one", watch.open(first))
        assertThrows(AEADBadTagException::class.java) { watch.open(first) }
        assertEquals("two", watch.open(second))
        assertEquals("ok", phone.open(watch.seal("ok")))
        val next = LinkCipher(watchKey)
        next.accept(phone.hello, watch.peer)
        assertThrows(AEADBadTagException::class.java) { next.open(first) }
    }
}
