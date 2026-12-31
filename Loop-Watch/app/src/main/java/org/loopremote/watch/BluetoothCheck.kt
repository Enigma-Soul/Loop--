package org.loopremote.watch

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import org.loopremote.watch.RadioLink.Action
import org.loopremote.watch.RadioLink.Field

@SuppressLint("MissingPermission")
internal class BluetoothCheck(private val context: Context, private val found: (String, String, Int) -> Unit, private val onStatus: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var scanner: BluetoothLeScanner? = null
    private var scan: ScanCallback? = null
    private var gatt: BluetoothGatt? = null
    private var timeout: Runnable? = null
    private var generation = 0
    private var port: AndroidRadio? = null
    var radio: RadioLink? = null
        private set
    var info: RadioLink.Info? = null
        private set
    val ready get() = info != null

    private val service = ParcelUuid(AndroidRadio.MAIN)

    private val devices = mutableMapOf<String, BluetoothDevice>()
    val connectingOrConnected get() = gatt != null
    val scanning get() = scan != null

    fun start() {
        release()
        val revision = generation
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                main.post {
                    if (generation != revision || scan !== this) return@post
                    val record = result.scanRecord ?: return@post
                    val label = record.deviceName.orEmpty().trim()
                    val advertised = record.serviceUuids?.contains(service) == true
                    if (!advertised && listOf("OrangeLink", "RileyLink", "RecycleLink").none {
                            label.startsWith(it, ignoreCase = true)
                        }) return@post
                    val address = result.device.address
                    devices[address] = result.device
                    found(address, label.ifBlank { "RileyLink" }, result.rssi)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                main.post {
                    if (generation == revision && scan === this) finish("蓝牙扫描失败（$errorCode）")
                }
            }
        }
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            val activeScanner = adapter?.bluetoothLeScanner
            if (activeScanner == null) {
                onStatus("请打开蓝牙并确认手表支持 BLE")
                return
            }
            scanner = activeScanner
            scan = callback
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            activeScanner.startScan(null, settings, callback)
            onStatus("正在查找附近设备")
            scheduleTimeout(12_000) {
                if (generation == revision && scan === callback) {
                    stopScan()
                    onStatus(if (devices.isEmpty()) "未发现设备，请检查是否被占用" else "发现 ${devices.size} 台设备")
                }
            }
        } catch (_: SecurityException) {
            finish("蓝牙扫描或连接权限不可用")
        } catch (_: IllegalStateException) {
            finish("蓝牙已关闭或扫描不可用")
        }
    }

    fun connect(address: String) {
        connect(devices[address] ?: return, false)
    }

    fun reconnect(address: String) {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        try {
            if (adapter == null || !adapter.isEnabled) return finish("请打开蓝牙")
            connect(adapter.getRemoteDevice(address), true)
        } catch (_: SecurityException) {
            finish("请授权蓝牙")
        }
    }

    private fun connect(device: BluetoothDevice, automatic: Boolean) {
        release()
        val revision = generation
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(connection: BluetoothGatt, status: Int, newState: Int) {
                main.post {
                    if (generation != revision || connection !== gatt) return@post
                    when {
                        status != BluetoothGatt.GATT_SUCCESS -> finish("蓝牙连接失败（$status）")
                        newState == BluetoothProfile.STATE_CONNECTED -> {
                            try {
                                if (!connection.discoverServices()) {
                                    finish("无法启动服务发现")
                                    return@post
                                }
                            } catch (_: SecurityException) {
                                finish("蓝牙连接权限不可用")
                                return@post
                            }
                            onStatus("已连接，正在检查 RileyLink 服务")
                            scheduleTimeout(12_000) {
                                if (generation == revision) finish("服务发现超时")
                            }
                        }
                        newState == BluetoothProfile.STATE_DISCONNECTED -> finish("蓝牙已断开")
                    }
                }
            }

            override fun onServicesDiscovered(connection: BluetoothGatt, status: Int) {
                main.post {
                    if (generation != revision || connection !== gatt) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        finish("服务发现失败（$status）")
                        return@post
                    }
                    val io = AndroidRadio(connection)
                    if (!io.supports(Field.DATA) || !io.supports(Field.COUNT) || !io.supports(Field.BLE)) {
                        finish("缺少 RileyLink 主服务或特征")
                        return@post
                    }
                    timeout?.let(main::removeCallbacks)
                    timeout = null
                    port = io
                    onStatus("正在读取设备固件")
                    radio = RadioLink(io, { version ->
                        info = version
                        onStatus("已连接")
                    }, ::finish)
                    radio?.start()
                }
            }

            private fun dispatch(connection: BluetoothGatt, run: (AndroidRadio, RadioLink) -> Unit) {
                main.post {
                    if (generation != revision || connection !== gatt) return@post
                    run(port ?: return@post, radio ?: return@post)
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                dispatch(g) { _, link ->
                    link.completed(Field.MTU, Action.WRITE, byteArrayOf(), status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
                dispatch(g) { _, link ->
                    link.completed(Field.RSSI, Action.READ, byteArrayOf(rssi.toByte()), status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                dispatch(g) { io, link ->
                    val field = io.field(descriptor.characteristic) ?: return@dispatch
                    link.completed(field, Action.SUBSCRIBE, byteArrayOf(),
                        status == BluetoothGatt.GATT_SUCCESS && descriptor.uuid == AndroidRadio.CCCD)
                }
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                dispatch(g) { io, link ->
                    link.completed(io.field(ch) ?: return@dispatch, Action.WRITE, byteArrayOf(),
                        status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                onCharacteristicRead(g, ch, ch.value?.clone() ?: byteArrayOf(), status)
            }

            override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                dispatch(g) { io, link ->
                    link.completed(io.field(ch) ?: return@dispatch, Action.READ, value, status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
                onCharacteristicChanged(g, ch, ch.value?.clone() ?: byteArrayOf())
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
                dispatch(g) { io, link -> link.notified(io.field(ch) ?: return@dispatch, value) }
            }
        }
        try {
            gatt = device.connectGatt(context, automatic, callback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) {
                finish("无法发起 BLE 连接")
                return
            }
            // 由系统等待已知设备回到范围内，避免持续主动扫描。
            if (automatic) {
                onStatus("等待设备回到附近")
                return
            }
            onStatus("正在连接蓝牙")
            scheduleTimeout(12_000) {
                if (generation == revision) finish("蓝牙连接超时")
            }
        } catch (_: SecurityException) {
            finish("蓝牙连接权限不可用")
        }
    }

    fun stop() {
        if (scan != null || gatt != null || devices.isNotEmpty()) finish("蓝牙已断开")
    }

    private fun finish(message: String) {
        release()
        onStatus(message)
    }

    private fun stopScan() {
        val active = scanner
        scan?.let { runCatching { active?.stopScan(it) } }
        scan = null
        scanner = null
    }

    private fun release() {
        info = null
        radio?.close()
        radio = null
        port = null
        devices.clear()
        generation++
        timeout?.let(main::removeCallbacks)
        timeout = null
        stopScan()
        gatt?.let { connection ->
            runCatching { connection.disconnect() }
            runCatching { connection.close() }
        }
        gatt = null
    }

    private fun scheduleTimeout(delay: Long, action: () -> Unit) {
        timeout?.let(main::removeCallbacks)
        timeout = Runnable(action).also { main.postDelayed(it, delay) }
    }
}
