package org.loopremote.watch

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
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
import java.util.UUID

@SuppressLint("MissingPermission")
internal class BluetoothCheck(private val context: Context, private val onStatus: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var scanner: BluetoothLeScanner? = null
    private var scan: ScanCallback? = null
    private var gatt: BluetoothGatt? = null
    private var timeout: Runnable? = null
    private var generation = 0
    var ready = false
        private set

    // 与 iOS RileyLinkBLEKit 的主服务和数据、响应计数特征一致。
    private val service = ParcelUuid.fromString("0235733B-99C5-4197-B856-69219C2A3845")
    private val data = UUID.fromString("C842E849-5028-42E2-867C-016ADADA9155")
    private val responseCount = UUID.fromString("6E6C7910-B89E-43A5-A0FE-50C5E2B81F4A")

    fun start(name: String) {
        release()
        val revision = generation
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                main.post {
                    if (generation != revision || scan !== this) return@post
                    val record = result.scanRecord ?: return@post
                    val label = record.deviceName.orEmpty()
                    val advertised = record.serviceUuids?.contains(service) == true
                    if (name.isBlank()) {
                        if (!advertised && !label.startsWith("OrangeLink", ignoreCase = true)) return@post
                    } else if (!label.equals(name, ignoreCase = true)) return@post
                    stopScan()
                    connect(result.device, revision)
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
            onStatus("正在扫描 OrangeLink")
            scheduleTimeout(12_000) {
                if (generation == revision && scan === callback) finish("未找到设备，请检查是否已被 iPhone 占用")
            }
        } catch (_: SecurityException) {
            finish("蓝牙扫描或连接权限不可用")
        } catch (_: IllegalStateException) {
            finish("蓝牙已关闭或扫描不可用")
        }
    }

    private fun connect(device: BluetoothDevice, revision: Int) {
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
                    val link = connection.getService(service.uuid)
                    if (link == null || link.getCharacteristic(data) == null ||
                        link.getCharacteristic(responseCount) == null) {
                        finish("缺少 RileyLink 主服务或特征")
                        return@post
                    }
                    timeout?.let(main::removeCallbacks)
                    timeout = null
                    ready = true
                    onStatus("RileyLink 已连接 · 前台保持连接")
                }
            }
        }
        try {
            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) {
                finish("无法发起 BLE 连接")
                return
            }
            onStatus("正在连接 OrangeLink")
            scheduleTimeout(12_000) {
                if (generation == revision) finish("蓝牙连接超时")
            }
        } catch (_: SecurityException) {
            finish("蓝牙连接权限不可用")
        }
    }

    fun stop() {
        if (scan != null || gatt != null) finish("蓝牙已断开")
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
        ready = false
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
