package org.loopremote.watch

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// 服务令牌只用于找到对端。设备私钥和会话密钥不会发送到服务器。
internal class LinkIdentity private constructor(private val keys: KeyPair) {
    val publicKey = (keys.public as ECPublicKey).let {
        byteArrayOf(4) + coordinate(it.w.affineX) + coordinate(it.w.affineY)
    }
    val privateKey: String get() = Base64.getEncoder().encodeToString(keys.private.encoded)

    fun agree(peer: ByteArray): ByteArray {
        val remote = decodeKey(peer, (keys.public as ECPublicKey).params)
        return KeyAgreement.getInstance("ECDH").run {
            init(keys.private)
            doPhase(remote, true)
            generateSecret()
        }
    }

    companion object {
        fun create() = LinkIdentity(KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        })

        fun load(privateKey: String, publicKey: String): LinkIdentity {
            val factory = KeyFactory.getInstance("EC")
            val key = factory.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKey)))
            val pub = decodeKey(Base64.getDecoder().decode(publicKey), (key as ECPrivateKey).params)
            return LinkIdentity(KeyPair(pub, key))
        }

        private fun decodeKey(data: ByteArray, parameters: ECParameterSpec): ECPublicKey {
            require(data.size == 65 && data.first() == 4.toByte())
            val point = ECPoint(BigInteger(1, data.copyOfRange(1, 33)), BigInteger(1, data.copyOfRange(33, 65)))
            return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, parameters)) as ECPublicKey
        }

        private fun coordinate(value: BigInteger): ByteArray {
            val data = value.toByteArray()
            return (ByteArray(32) + data).takeLast(32).toByteArray()
        }
    }
}

internal class LinkCipher(
    private val identity: LinkIdentity,
    private val watch: Boolean = true
) {
    private val random = SecureRandom()
    val hello = byteArrayOf(1) + ByteArray(16).also(random::nextBytes) + identity.publicKey
    private lateinit var sending: SecretKeySpec
    private lateinit var receiving: SecretKeySpec
    private var sent = 0L
    private var received = 0L
    lateinit var peer: String
        private set

    fun accept(frame: ByteArray, pinned: String?): String {
        require(!::sending.isInitialized && frame.size == 82 && frame[0] == 1.toByte())
        val publicKey = frame.copyOfRange(17, 82)
        require(!identity.publicKey.contentEquals(publicKey))
        peer = Base64.getEncoder().encodeToString(publicKey)
        require(pinned == null || pinned == peer)
        val transcript = if (watch) frame + hello else hello + frame
        val shared = identity.agree(publicKey)
        // 和 CryptoKit 的 X9.63 SHA-256 单块派生保持一致，收发密钥分离。
        fun derive(purpose: String) = MessageDigest.getInstance("SHA-256").run {
            update(shared)
            update(byteArrayOf(0, 0, 0, 1))
            update("LoopLink/1/$purpose".encodeToByteArray())
            digest(transcript)
        }
        sending = SecretKeySpec(derive(if (watch) "watch" else "phone"), "AES")
        receiving = SecretKeySpec(derive(if (watch) "phone" else "watch"), "AES")
        val code = derive("check").take(4).joinToString("") { "%02X".format(it) }
        shared.fill(0)
        return code
    }

    fun seal(text: String): ByteArray {
        val payload = text.encodeToByteArray()
        require(payload.size in 1..2019)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, sending)
        require(cipher.iv.size == 12)
        cipher.updateAAD(ByteBuffer.allocate(8).putLong(sent++).array())
        return byteArrayOf(2) + cipher.iv + cipher.doFinal(payload)
    }

    fun open(frame: ByteArray): String {
        require(frame.size in 30..2048 && frame[0] == 2.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, receiving, GCMParameterSpec(128, frame, 1, 12))
        cipher.updateAAD(ByteBuffer.allocate(8).putLong(received).array())
        val data = cipher.doFinal(frame, 13, frame.size - 13)
        received++
        return data.decodeToString(throwOnInvalidSequence = true)
    }
}
