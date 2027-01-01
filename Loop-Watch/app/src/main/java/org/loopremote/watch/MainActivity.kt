package org.loopremote.watch

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.app.AlertDialog
import android.graphics.Bitmap
import android.net.Uri
import android.view.WindowManager
import android.widget.ImageView
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.text.TextUtils
import android.graphics.Color
import android.view.View
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.graphics.Typeface
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private var pairingDialog: Dialog? = null
    private var confirmation: AlertDialog? = null
    private var service: LinkService? = null
    private var bound = false
    private val binding = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val current = (binder as LinkService.LocalBinder).service
            service = current
            current.changed = ::render
            current.found = ::deviceFound
            connection?.let(current::configure)
            render()
            if (page == Page.DEVICES && !current.remembered && !current.bluetooth.connectingOrConnected) {
                requestBluetoothCheck()
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            server.text = "未连接"
            link.text = "未连接"
            task.text = "暂停"
        }
    }
    private lateinit var store: ConnectionStore
    private lateinit var body: LinearLayout
    private lateinit var server: TextView
    private lateinit var link: TextView
    private lateinit var task: TextView
    private lateinit var scanStatus: TextView
    private lateinit var list: LinearLayout
    private val rows = mutableMapOf<String, TextView>()
    private var page = Page.HOME
    private enum class Page { HOME, SETTINGS, SERVER, DEVICES }
    private var connection: Connection? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ConnectionStore(this)
        connection = runCatching { store.load() }.getOrNull()
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            val pending = filesDir.resolve("setup.json")
            if (pending.exists()) {
                runCatching {
                    val config = Connection.fromJson(pending.readText())
                    store.save(config)
                    connection = config
                    filesDir.resolve("setup.ok").createNewFile()
                }.onFailure {
                    Toast.makeText(this, "导入失败，请检查配置", Toast.LENGTH_LONG).show()
                }
                pending.delete()
            }
        }
        server = label(if (connection == null) "未配置" else "未连接")
        link = label("未连接")
        task = label("空闲")
        scanStatus = label("")
        home()
    }

    private fun TextView.showValue(value: String) {
        if (text != value) text = value
    }

    private fun render() {
        if (!visible) return
        val current = service ?: return
        if (page == Page.HOME) {
            server.showValue(current.server)
            link.showValue(current.link)
            task.showValue(current.bridge.message ?: current.task)
        }
        val code = current.bridge.checkCode
        if (code == null) {
            confirmation?.dismiss()
        } else if (confirmation == null && !isFinishing) {
            pairingDialog?.dismiss()
            confirmation = AlertDialog.Builder(this)
                .setTitle("核对手机")
                .setMessage("$code\n仅在两端一致且设备与人体断开时允许台架通信。")
                .setPositiveButton("一致") { _, _ -> current.bridge.approve(code) }
                .setNegativeButton("拒绝") { _, _ -> current.bridge.stop() }
                .setCancelable(false)
                .create().apply {
                    window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    setOnDismissListener {
                        confirmation = null
                        if (current.bridge.checkCode != code) render()
                    }
                    show()
                }
        }
        if (page != Page.DEVICES) return
        scanStatus.showValue(if (current.bluetooth.ready) current.link else current.message)
        val canDisconnect = current.bluetooth.connectingOrConnected || current.remembered
        refreshAction.showValue(if (canDisconnect) "断开连接" else "重新扫描")
    }

    private lateinit var refreshAction: TextView

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float = 14f) = TextView(this).apply {
        text = value
        textSize = size
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun screen(target: Page, title: String) {
        page = target
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(24), dp(22), dp(36))
        }
        if (target == Page.HOME) {
            body.setBackgroundColor(Color.BLACK)
            body.setPadding(dp(24), dp(18), dp(24), dp(20))
            setContentView(body)
            return
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isVerticalScrollBarEnabled = false
            addView(body)
        })
        body.addView(label(title, 16f).apply { setTypeface(null, Typeface.BOLD) })
    }

    private fun row(title: String, parent: LinearLayout = body, click: () -> Unit): TextView {
        parent.addView(View(this).apply { setBackgroundColor(0xff23272c.toInt()) }, -1, dp(1))
        return label(title, 16f).apply {
            minHeight = dp(48)
            setBackgroundResource(android.R.drawable.list_selector_background)
            setOnClickListener { click() }
            parent.addView(this, -1, -2)
        }
    }

    private fun detail(title: String, value: TextView) {
        body.addView(label(title, 12f).apply { setTextColor(0xff78dccc.toInt()) })
        (value.parent as? LinearLayout)?.removeView(value)
        if (page == Page.HOME) {
            value.maxLines = 1
            value.ellipsize = TextUtils.TruncateAt.END
            value.setPadding(0, 0, 0, 0)
            body.addView(value, LinearLayout.LayoutParams(-1, 0, 1f))
        } else body.addView(value)
    }

    private fun home() {
        screen(Page.HOME, "Loop")
        detail("服务器", server)
        detail("蓝牙", link)
        detail("当前任务", task)
        row("设置") { settings() }
        render()
    }

    private fun settings() {
        screen(Page.SETTINGS, "设置")
        row("服务设置") { configure() }
        row("手机配对") { showPairingCode() }
        row("解除配对") {
            AlertDialog.Builder(this).setMessage("断开远程连接并清除手机授权？")
                .setPositiveButton("解除") { _, _ -> service?.bridge?.forget() }
                .setNegativeButton("取消", null).show()
        }
        if (service?.bridge?.needsReview == true) {
            row("核对通信") {
                AlertDialog.Builder(this).setMessage("上次发送结果未知。请独立核对设备记录，切勿重复发送。确认已核对？")
                    .setPositiveButton("已核对") { _, _ -> service?.bridge?.reviewed(); home() }
                    .setNegativeButton("取消", null).show()
            }
        }
        row("蓝牙设备") { devices() }
        row("停止后台") {
            stopService(Intent(this, LinkService::class.java))
            finish()
        }
        row("返回首页") { home() }
    }

    private fun showPairingCode() {
        val target = connection ?: return configure()
        if (service?.bluetooth?.ready == true) service?.bridge?.allowPairing()
        else Toast.makeText(this, "远程配对需先连接蓝牙设备", Toast.LENGTH_SHORT).show()
        val link = target.endpoint.trimEnd('/').replaceFirst("https://", "loopserver://") +
            "#token=" + Uri.encode(target.simulator)
        // 圆屏内接正方形，保留二维码白边并按整数像素绘制。
        val size = minOf(window.decorView.width, window.decorView.height) * 7 / 10
        val bitmap = runCatching {
            val matrix = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, size, size)
            require(matrix.width == size)
            val pixels = IntArray(size * size) {
                if (matrix[it % size, it / size]) Color.BLACK else Color.WHITE
            }
            Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        }.getOrElse {
            Toast.makeText(this, "配对码生成失败，请检查服务设置", Toast.LENGTH_SHORT).show()
            return
        }
        val dialog = Dialog(this, android.R.style.Theme_Material_NoActionBar_Fullscreen)
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageBitmap(bitmap)
            contentDescription = "手机配对码，点击关闭"
            setOnClickListener { dialog.dismiss() }
        }
        val close = Runnable { dialog.dismiss() }
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setContentView(image)
        dialog.setOnDismissListener {
            image.removeCallbacks(close)
            image.setImageDrawable(null)
            pairingDialog = null
        }
        pairingDialog = dialog
        dialog.show()
        image.postDelayed(close, 60_000)
    }

    private var visible = false

    override fun onResume() {
        super.onResume()
        visible = true
        render()
    }

    override fun onPause() {
        visible = false
        confirmation?.dismiss()
        pairingDialog?.dismiss()
        super.onPause()
    }

    private fun devices() {
        screen(Page.DEVICES, "蓝牙设备")
        detail("连接状态", scanStatus)
        rows.clear()
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(list, -1, -2)
        refreshAction = row("重新扫描") {
            val current = service ?: run {
                requestBluetoothCheck()
                return@row
            }
            if (current.bluetooth.connectingOrConnected || current.remembered) current.disconnect()
            else requestBluetoothCheck()
        }
        row("返回设置") { leaveDevices() }
        render()
        val current = service ?: return
        if (!current.remembered && !current.bluetooth.connectingOrConnected) requestBluetoothCheck()
    }

    private fun scan() {
        val current = service ?: return
        if (page != Page.DEVICES || current.bluetooth.scanning ||
            current.bluetooth.connectingOrConnected || current.remembered) return
        list.removeAllViews()
        rows.clear()
        current.bluetooth.start()
    }

    private fun deviceFound(address: String, name: String, signal: Int) {
        if (page != Page.DEVICES) return
        val entry = rows.getOrPut(address) {
            row("", list) {
                list.removeAllViews()
                rows.clear()
                refreshAction.text = "断开连接"
                service?.choose(address, name)
            }.apply { textSize = 13f }
        }
        entry.showValue("$name\n$address · $signal dBm")
    }

    private fun leaveDevices() {
        service?.bluetooth?.let { if (!it.connectingOrConnected) it.stop() }
        settings()
    }

    @Deprecated("兼容旧版手表返回键")
    override fun onBackPressed() {
        when (page) {
            Page.HOME -> finish()
            Page.SETTINGS -> home()
            Page.SERVER -> settings()
            Page.DEVICES -> leaveDevices()
        }
    }

    override fun onStart() {
        super.onStart()
        if (Build.VERSION.SDK_INT >= 34 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestBluetoothCheck()
        } else startLink()
    }

    private fun startLink() {
        if (bound) return
        val intent = Intent(this, LinkService::class.java)
        startForegroundService(intent)
        bound = bindService(intent, binding, BIND_AUTO_CREATE)
    }

    override fun onStop() {
        service?.let {
            it.changed = null
            it.found = null
            if (it.bluetooth.scanning) it.bluetooth.stop()
        }
        if (bound) unbindService(binding)
        bound = false
        service = null
        super.onStop()
    }

    private fun requestBluetoothCheck() {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            if (!bound) startLink() else scan()
        }
        else requestPermissions(missing.toTypedArray(), BLUETOOTH_CHECK_PERMISSION)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != BLUETOOTH_CHECK_PERMISSION) return
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            if (!bound) startLink() else scan()
        } else {
            Toast.makeText(this, "请允许扫描和连接附近设备", Toast.LENGTH_SHORT).show()
        }
    }

    private fun configure() {
        screen(Page.SERVER, "服务设置")
        fun field(title: String, initial: String, secret: Boolean = false) = EditText(this).apply {
            hint = title
            inputType = InputType.TYPE_CLASS_TEXT or
                if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setText(initial)
            textSize = 14f
            body.addView(this, -1, -2)
        }
        val endpoint = field("HTTPS 地址", connection?.endpoint.orEmpty())
        val token = field("台架令牌", connection?.simulator.orEmpty(), true)
        row("保存连接") {
            runCatching {
                Connection(endpoint.text.toString().trim(), token.text.toString().trim()).also(store::save)
            }.onSuccess {
                connection = it
                service?.configure(it)
                home()
            }.onFailure {
                Toast.makeText(this, "请检查 HTTPS 地址和令牌", Toast.LENGTH_SHORT).show()
            }
        }
        row("返回设置") { settings() }
    }

    private companion object {
        const val BLUETOOTH_CHECK_PERMISSION = 10
    }
}
