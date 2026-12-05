package expo.modules.devicelink

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.util.Base64
import expo.modules.kotlin.Promise
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/**
 * Permissions (BLUETOOTH_SCAN / BLUETOOTH_CONNECT, or location before Android 12)
 * are requested from JS with requestAndroidPermissions().
 * GATT allows one operation at a time per device; the JS side queues them.
 */
@SuppressLint("MissingPermission")
class BleManager(private val context: Context, private val emit: Emitter) {
  private val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
  private val gatts = ConcurrentHashMap<String, BluetoothGatt>()
  private val pendingConnect = ConcurrentHashMap<String, Promise>()
  private val pendingOp = ConcurrentHashMap<String, Promise>()
  private val mtus = ConcurrentHashMap<String, Int>()
  private var scanCallback: ScanCallback? = null

  fun startScan(serviceUuids: List<String>) {
    val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
      ?: throw IllegalStateException("Bluetooth is off or unavailable")
    stopScan()
    val filters = serviceUuids.map { ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID.fromString(it))).build() }
    val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
    val callback = object : ScanCallback() {
      override fun onScanResult(callbackType: Int, result: ScanResult) {
        emit(
          "onBleDevice",
          mapOf(
            "id" to result.device.address,
            "name" to (result.scanRecord?.deviceName ?: result.device.name),
            "rssi" to result.rssi
          )
        )
      }
    }
    scanCallback = callback
    scanner.startScan(filters, settings, callback)
  }

  fun stopScan() {
    scanCallback?.let { cb -> runCatching { adapter?.bluetoothLeScanner?.stopScan(cb) } }
    scanCallback = null
  }

  fun connect(deviceId: String, promise: Promise) {
    val device = runCatching { adapter?.getRemoteDevice(deviceId) }.getOrNull()
      ?: return promise.reject("ERR_BLE_DEVICE", "Unknown device $deviceId", null)
    gatts.remove(deviceId)?.close()
    pendingConnect[deviceId] = promise
    gatts[deviceId] = device.connectGatt(context, false, gattCallback(deviceId), BluetoothDevice.TRANSPORT_LE)
  }

  fun write(deviceId: String, service: String, characteristic: String, base64: String, withResponse: Boolean, promise: Promise) {
    val gatt = gatts[deviceId] ?: return promise.reject("ERR_BLE_NOT_CONNECTED", "Device $deviceId is not connected", null)
    val c = findCharacteristic(gatt, service, characteristic)
      ?: return promise.reject("ERR_BLE_CHARACTERISTIC", "Characteristic $characteristic not found", null)
    val bytes = Base64.decode(base64, Base64.DEFAULT)
    val type = if (withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
    if (pendingOp.putIfAbsent(deviceId, promise) != null) {
      return promise.reject("ERR_BLE_BUSY", "Another operation is in progress on $deviceId", null)
    }
    val started = if (Build.VERSION.SDK_INT >= 33) {
      gatt.writeCharacteristic(c, bytes, type) == BluetoothStatusCodes.SUCCESS
    } else {
      legacyWriteCharacteristic(gatt, c, bytes, type)
    }
    if (!started) pendingOp.remove(deviceId)?.reject("ERR_BLE_WRITE", "Write could not be started", null)
  }

  fun setNotify(deviceId: String, service: String, characteristic: String, enable: Boolean, promise: Promise) {
    val gatt = gatts[deviceId] ?: return promise.reject("ERR_BLE_NOT_CONNECTED", "Device $deviceId is not connected", null)
    val c = findCharacteristic(gatt, service, characteristic)
      ?: return promise.reject("ERR_BLE_CHARACTERISTIC", "Characteristic $characteristic not found", null)
    if (!gatt.setCharacteristicNotification(c, enable)) {
      return promise.reject("ERR_BLE_NOTIFY", "Could not change notifications", null)
    }
    val descriptor = c.getDescriptor(CCCD) ?: return promise.resolve(null)
    val value = when {
      !enable -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
      (c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
      else -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
    }
    if (pendingOp.putIfAbsent(deviceId, promise) != null) {
      return promise.reject("ERR_BLE_BUSY", "Another operation is in progress on $deviceId", null)
    }
    val started = if (Build.VERSION.SDK_INT >= 33) {
      gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
    } else {
      legacyWriteDescriptor(gatt, descriptor, value)
    }
    if (!started) pendingOp.remove(deviceId)?.reject("ERR_BLE_NOTIFY", "Could not write descriptor", null)
  }

  /** Explicit disconnect: no onBleDisconnect event is sent. */
  fun disconnect(deviceId: String) {
    pendingConnect.remove(deviceId)?.reject("ERR_BLE_CONNECT", "Disconnected", null)
    pendingOp.remove(deviceId)?.reject("ERR_BLE_DISCONNECTED", "Disconnected", null)
    gatts.remove(deviceId)?.let {
      it.disconnect()
      it.close()
    }
  }

  fun closeAll() {
    stopScan()
    gatts.keys.toList().forEach(::disconnect)
  }

  @Suppress("DEPRECATION")
  private fun legacyWriteCharacteristic(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, bytes: ByteArray, type: Int): Boolean {
    c.writeType = type
    c.value = bytes
    return gatt.writeCharacteristic(c)
  }

  @Suppress("DEPRECATION")
  private fun legacyWriteDescriptor(gatt: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean {
    d.value = value
    return gatt.writeDescriptor(d)
  }

  private fun findCharacteristic(gatt: BluetoothGatt, service: String, characteristic: String) =
    gatt.getService(UUID.fromString(service))?.getCharacteristic(UUID.fromString(characteristic))

  private fun finishOp(deviceId: String, status: Int) {
    val promise = pendingOp.remove(deviceId) ?: return
    if (status == BluetoothGatt.GATT_SUCCESS) promise.resolve(null)
    else promise.reject("ERR_BLE_GATT", "GATT operation failed (status $status)", null)
  }

  private fun notify(deviceId: String, c: BluetoothGattCharacteristic, value: ByteArray) {
    emit(
      "onBleNotify",
      mapOf(
        "deviceId" to deviceId,
        "service" to c.service.uuid.toString(),
        "characteristic" to c.uuid.toString(),
        "data" to Base64.encodeToString(value, Base64.NO_WRAP)
      )
    )
  }

  private fun gattCallback(deviceId: String) = object : BluetoothGattCallback() {
    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
      if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
        // Ask for a large MTU so printers can receive bigger chunks; services are discovered after.
        if (!gatt.requestMtu(517)) gatt.discoverServices()
      } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
        gatt.close()
        if (gatts[deviceId] !== gatt) return // closed by disconnect()
        gatts.remove(deviceId)
        pendingOp.remove(deviceId)?.reject("ERR_BLE_DISCONNECTED", "Device disconnected", null)
        val connecting = pendingConnect.remove(deviceId)
        if (connecting != null) {
          connecting.reject("ERR_BLE_CONNECT", "Connection failed (status $status)", null)
        } else {
          emit("onBleDisconnect", mapOf("deviceId" to deviceId, "error" to if (status == BluetoothGatt.GATT_SUCCESS) null else "GATT status $status"))
        }
      }
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
      mtus[deviceId] = if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23
      gatt.discoverServices()
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
      val promise = pendingConnect.remove(deviceId) ?: return
      if (status != BluetoothGatt.GATT_SUCCESS) {
        promise.reject("ERR_BLE_CONNECT", "Service discovery failed (status $status)", null)
        disconnect(deviceId)
        return
      }
      promise.resolve(
        mapOf(
          "mtu" to (mtus[deviceId] ?: 23),
          "services" to gatt.services.map { s ->
            mapOf(
              "uuid" to s.uuid.toString(),
              "characteristics" to s.characteristics.map { c ->
                mapOf("uuid" to c.uuid.toString(), "properties" to properties(c.properties))
              }
            )
          }
        )
      )
    }

    override fun onCharacteristicWrite(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
      finishOp(deviceId, status)

    override fun onDescriptorWrite(gatt: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
      finishOp(deviceId, status)

    // Android 13+
    override fun onCharacteristicChanged(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) =
      notify(deviceId, c, value)

    // Android 12 and below
    @Deprecated("Replaced by the ByteArray overload on Android 13")
    @Suppress("DEPRECATION")
    override fun onCharacteristicChanged(gatt: BluetoothGatt, c: BluetoothGattCharacteristic) {
      if (Build.VERSION.SDK_INT < 33) notify(deviceId, c, c.value ?: ByteArray(0))
    }
  }

  private fun properties(p: Int) = buildList {
    if ((p and BluetoothGattCharacteristic.PROPERTY_READ) != 0) add("read")
    if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) add("write")
    if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) add("writeWithoutResponse")
    if ((p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) add("notify")
    if ((p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) add("indicate")
  }
}
