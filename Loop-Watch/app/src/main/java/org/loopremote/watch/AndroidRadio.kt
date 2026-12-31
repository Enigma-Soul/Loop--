package org.loopremote.watch

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.UUID
import org.loopremote.watch.RadioLink.Action
import org.loopremote.watch.RadioLink.Field

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal class AndroidRadio(private val gatt: BluetoothGatt) : RadioLink.Port {
    private val handler = Handler(Looper.getMainLooper())
    private val fields = buildMap<Field, BluetoothGattCharacteristic> {
        val main = gatt.getService(MAIN)
        val orange = gatt.getService(UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E"))
        fun mainField(key: Field, uuid: String) {
            main?.getCharacteristic(UUID.fromString(uuid))?.let { put(key, it) }
        }
        mainField(Field.DATA, "C842E849-5028-42E2-867C-016ADADA9155")
        mainField(Field.COUNT, "6E6C7910-B89E-43A5-A0FE-50C5E2B81F4A")
        mainField(Field.NAME, "D93B2AF0-1E28-11E4-8C21-0800200C9A66")
        mainField(Field.TICK, "6E6C7910-B89E-43A5-78AF-50C5E2B86F7E")
        mainField(Field.BLE, "30D99DC9-7C91-4295-A051-0A104D238CF2")
        mainField(Field.LED, "C6D84241-F1A7-4F9C-A25F-FCE16732F14E")
        orange?.getCharacteristic(UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E"))
            ?.let { put(Field.ORANGE_RX, it) }
        orange?.getCharacteristic(UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E"))
            ?.let { put(Field.ORANGE_TX, it) }
        gatt.getService(UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb"))
            ?.getCharacteristic(UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb"))
            ?.let { put(Field.BATTERY, it) }
    }

    fun field(characteristic: BluetoothGattCharacteristic) =
        fields.entries.firstOrNull { it.value === characteristic }?.key

    override fun supports(field: Field) = field == Field.RSSI || field in fields

    override fun now() = SystemClock.elapsedRealtime()

    override fun schedule(ms: Long, callback: (() -> Unit)?) {
        handler.removeCallbacksAndMessages(null)
        if (callback != null) handler.postDelayed({ callback() }, ms)
    }

    override fun begin(field: Field, action: Action, value: ByteArray) = try {
        when (field) {
            Field.MTU -> gatt.requestMtu(247)
            Field.RSSI -> gatt.readRemoteRssi()
            else -> fields[field]?.let { ch ->
                when (action) {
                    Action.READ -> gatt.readCharacteristic(ch)
                    Action.SUBSCRIBE -> subscribe(ch)
                    Action.WRITE -> write(ch, value)
                }
            } ?: false
        }
    } catch (_: RuntimeException) {
        false
    }

    private fun subscribe(ch: BluetoothGattCharacteristic): Boolean {
        val descriptor = ch.getDescriptor(CCCD) ?: return false
        if (!gatt.setCharacteristicNotification(ch, true)) return false
        val mode = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(descriptor, mode) == BluetoothStatusCodes.SUCCESS
        } else {
            descriptor.value = mode
            gatt.writeDescriptor(descriptor)
        }
    }

    private fun write(ch: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        val type = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        if (field(ch) == Field.DATA && type != BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) return false
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(ch, value, type) == BluetoothStatusCodes.SUCCESS
        } else {
            ch.writeType = type
            ch.value = value
            gatt.writeCharacteristic(ch)
        }
    }

    companion object {
        val MAIN: UUID = UUID.fromString("0235733B-99C5-4197-B856-69219C2A3845")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
