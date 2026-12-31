package org.loopremote.watch

import android.app.*
import android.content.Intent
import android.os.Binder
import android.os.Handler
import android.os.Looper

internal class LinkService : Service() {
    inner class LocalBinder : Binder() {
        val service get() = this@LinkService
    }

    private val prefs by lazy { getSharedPreferences("link", MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private val retry = Runnable { resumeLink() }
    private var backoff = 5000L
    private var selected = ""
    private var address = ""
    private var reported = false
    private var config: Connection? = null
    var changed: (() -> Unit)? = null
    var found: ((String, String, Int) -> Unit)? = null
    var server = "未配置"
    var task = "空闲"
    var message = "未连接"
    val bluetooth = BluetoothCheck(this, { id, name, rssi -> found?.invoke(id, name, rssi) }, ::updateLink)
    val bridge by lazy { WatchBridge(ConnectionStore(this), bluetooth) { changed?.invoke() } }
    val link get() = when {
        bluetooth.ready -> selected
        bluetooth.connectingOrConnected -> "连接中"
        else -> "未连接"
    }
    val remembered get() = prefs.contains("address")
    private val stream = WatchStream({ bluetooth.ready }, { task = it; changed?.invoke() }) {
        server = it
        changed?.invoke()
    }

    override fun onBind(intent: Intent) = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channel = "connection"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "后台连接", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        startForeground(1, Notification.Builder(this, channel)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Loop Watch")
            .setContentText("后台连接服务运行中")
            .setContentIntent(open).setOngoing(true).build())
        runCatching { ConnectionStore(this).load() }.getOrNull()?.let(::configure)
        resumeLink()
        return START_STICKY
    }

    fun configure(target: Connection) {
        if (target == config) return
        config = target
        stream.start(target)
        bridge.update(config, address)
    }

    fun choose(id: String, name: String) {
        handler.removeCallbacks(retry)
        address = id
        selected = "$name · ${id.takeLast(5)}"
        bluetooth.connect(id)
    }

    fun disconnect() {
        handler.removeCallbacks(retry)
        bridge.stop()
        prefs.edit().clear().apply()
        if (bluetooth.connectingOrConnected || bluetooth.scanning) bluetooth.stop()
        else updateLink("未连接")
    }

    fun resumeLink() {
        if (bluetooth.connectingOrConnected || bluetooth.scanning) return
        address = prefs.getString("address", null) ?: return
        selected = prefs.getString("label", null) ?: return
        handler.removeCallbacks(retry)
        bluetooth.reconnect(address)
    }

    private fun updateLink(status: String) {
        message = status
        if (bluetooth.ready) {
            prefs.edit().putString("address", address).putString("label", selected).apply()
            backoff = 5000L
        } else if (remembered && !bluetooth.connectingOrConnected && !bluetooth.scanning) {
            handler.removeCallbacks(retry)
            handler.postDelayed(retry, backoff)
            backoff = (backoff * 2).coerceAtMost(120000L)
        }
        if (reported != bluetooth.ready) {
            reported = bluetooth.ready
            bridge.update(config, address)
            stream.report()
        }
        changed?.invoke()
    }

    override fun onDestroy() {
        stream.stop()
        bridge.stop()
        bluetooth.stop()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
