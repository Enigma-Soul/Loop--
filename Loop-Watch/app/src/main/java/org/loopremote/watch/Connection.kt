package org.loopremote.watch

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class Connection(val endpoint: String, val simulator: String) {
    private val base = URI(endpoint)

    init {
        require(base.scheme == "https" && base.host != null &&
            base.userInfo == null && base.query == null && base.fragment == null)
        require(simulator.length >= 32 && simulator.all { it.code in 33..126 })
        endpoint.toHttpUrl()
    }

    fun toJson() = JSONObject().put("endpoint", endpoint)
        .put("simulator", simulator).toString()

    companion object {
        fun fromJson(value: String): Connection = JSONObject(value).let {
            Connection(it.getString("endpoint"), it.getString("simulator"))
        }
    }
}


internal class ConnectionStore(context: Context) {
    private val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
    private val alias = "loop-remote-connection"

    private fun key(): SecretKey {
        val storage = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (storage.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    fun load(): Connection? {
        return read("encrypted")?.let { Connection.fromJson(it) }
    }

    fun save(connection: Connection) {
        write("encrypted", connection.toJson())
    }

    fun binding(target: Connection, device: String): Binding? {
        val entry = read("binding")?.let(::JSONObject) ?: return null
        if (device != entry.getString("device") || Connection.fromJson(entry.getString("origin")) != target) return null
        return Binding(
            LinkIdentity.load(entry.getString("private"), entry.getString("public")),
            entry.getString("phone"),
            entry.getString("id")
        )
    }

    fun bind(target: Connection, device: String, binding: Binding) {
        val entry = JSONObject().put("origin", target.toJson()).put("device", device)
            .put("private", binding.identity.privateKey)
            .put("public", java.util.Base64.getEncoder().encodeToString(binding.identity.publicKey))
            .put("phone", binding.phone).put("id", binding.id)
        write("binding", entry.toString())
    }

    fun forget() = preferences.edit().remove("binding").commit()

    // 断电或网络中断后仍须区分未确认的发送与未发送。
    val uncertain get() = preferences.getBoolean("uncertain", false)
    fun markUncertain(value: Boolean): Boolean {
        if (preferences.edit().putBoolean("uncertain", value).commit()) return true
        // commit 失败时内存值也可能已经改变，保持本进程和下次启动都尽量锁定。
        preferences.edit().putBoolean("uncertain", true).apply()
        return false
    }

    private fun read(name: String): String? {
        val encrypted = preferences.getString(name, null) ?: return null
        val bytes = Base64.decode(encrypted, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        if (name == "binding") cipher.updateAAD(name.encodeToByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
    }

    private fun write(name: String, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        if (name == "binding") cipher.updateAAD(name.encodeToByteArray())
        val encrypted = cipher.iv + cipher.doFinal(value.encodeToByteArray())
        check(preferences.edit().putString(name, Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
    }
}
