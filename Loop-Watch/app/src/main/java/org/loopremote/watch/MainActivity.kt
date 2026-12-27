package org.loopremote.watch

import android.Manifest
import android.app.Activity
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
    private lateinit var stream: WatchStream
    private lateinit var store: ConnectionStore
    private lateinit var body: LinearLayout
    private lateinit var server: TextView
    private lateinit var link: TextView
    private lateinit var task: TextView
    private lateinit var scanStatus: TextView
    private lateinit var list: LinearLayout
    private val rows = mutableMapOf<String, TextView>()
    private var selected = ""
    private var page = Page.HOME
    private enum class Page { HOME, SETTINGS, SERVER, DEVICES }
    private lateinit var bluetoothCheck: BluetoothCheck
    private var connection: Connection? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ConnectionStore(this)
        stream = WatchStream({ bluetoothCheck.ready }, { task.text = it }) { server.text = it }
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
        server = label("未配置")
        link = label("未连接")
        task = label("空闲")
        scanStatus = label("")
        bluetoothCheck = BluetoothCheck(this, ::deviceFound) { message ->
            scanStatus.text = message
            link.text = if (bluetoothCheck.connectingOrConnected) "$selected · $message" else "未连接"
            if (page == Page.DEVICES && !bluetoothCheck.connectingOrConnected) {
                refreshAction.text = "重新扫描   ›"
            }
            stream.report()
        }
        home()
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
        body.addView(value)
    }

    private fun home() {
        screen(Page.HOME, "Loop")
        detail("服务器", server)
        detail("蓝牙", link)
        detail("当前任务", task)
        row("设置   ›") { settings() }
    }

    private fun settings() {
        screen(Page.SETTINGS, "设置")
        row("服务器连接   ›") { configure() }
        row("蓝牙设备   ›") { devices() }
        row("返回首页") { home() }
    }

    private fun devices() {
        screen(Page.DEVICES, "蓝牙设备")
        detail("前台连接", scanStatus)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(list, -1, -2)
        refreshAction = row("重新扫描   ›") {
            if (bluetoothCheck.connectingOrConnected) bluetoothCheck.stop() else requestBluetoothCheck()
        }
        row("返回设置") { leaveDevices() }
        if (bluetoothCheck.connectingOrConnected) {
            scanStatus.text = link.text
            refreshAction.text = "断开连接"
        } else requestBluetoothCheck()
    }

    private fun scan() {
        if (page != Page.DEVICES || bluetoothCheck.scanning) return
        list.removeAllViews()
        rows.clear()
        bluetoothCheck.start()
    }

    private fun deviceFound(address: String, name: String, signal: Int) {
        if (page != Page.DEVICES) return
        val entry = rows.getOrPut(address) {
            row("", list) {
                selected = "$name · ${address.takeLast(5)}"
                list.removeAllViews()
                rows.clear()
                refreshAction.text = "断开连接"
                bluetoothCheck.connect(address)
            }.apply { textSize = 13f }
        }
        entry.text = "$name  ›\n$address · $signal dBm"
    }

    private fun leaveDevices() {
        if (!bluetoothCheck.connectingOrConnected) bluetoothCheck.stop()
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
        connection?.let(stream::start)
    }

    override fun onStop() {
        bluetoothCheck.stop()
        stream.stop()
        if (page == Page.DEVICES) {
            rows.clear()
            list.removeAllViews()
        }
        super.onStop()
    }

    private fun requestBluetoothCheck() {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) scan()
        else requestPermissions(missing.toTypedArray(), BLUETOOTH_CHECK_PERMISSION)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != BLUETOOTH_CHECK_PERMISSION) return
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            scan()
        } else {
            Toast.makeText(this, "请允许扫描和连接附近设备", Toast.LENGTH_SHORT).show()
        }
    }

    private fun configure() {
        screen(Page.SERVER, "服务器连接")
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
        row("保存并连接") {
            runCatching {
                Connection(endpoint.text.toString().trim(), token.text.toString().trim()).also(store::save)
            }.onSuccess {
                connection = it
                stream.start(it)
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
