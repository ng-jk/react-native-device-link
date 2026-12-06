package expo.modules.devicelink

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Base64
import androidx.core.content.ContextCompat
import expo.modules.interfaces.permissions.Permissions
import expo.modules.interfaces.permissions.PermissionsResponseListener
import expo.modules.interfaces.permissions.PermissionsStatus
import expo.modules.kotlin.Promise
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal fun hasVideoInterface(device: UsbDevice): Boolean =
  (0 until device.interfaceCount).any { device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO }

/**
 * Shows the system USB permission dialog if needed and reports whether access was granted.
 * Android 9+ refuses USB access to any device with a video interface (webcams, but also
 * composite devices such as a printer that has a camera) unless the app holds CAMERA, and
 * does so without showing a dialog. So for those devices CAMERA is requested first.
 */
internal fun requestUsbPermission(context: Context, device: UsbDevice, permissions: Permissions?, onResult: (Boolean) -> Unit) {
  val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
  if (usb.hasPermission(device)) return onResult(true)
  val camera = android.Manifest.permission.CAMERA
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && hasVideoInterface(device) &&
    permissions != null && !permissions.hasGrantedPermissions(camera)
  ) {
    permissions.askForPermissions(PermissionsResponseListener { result ->
      if (result[camera]?.status == PermissionsStatus.GRANTED) requestUsbPermission(context, device, null, onResult)
      else onResult(false)
    }, camera)
    return
  }

  val action = "${context.packageName}.DEVICE_LINK_USB_PERMISSION"
  val receiver = object : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
      context.unregisterReceiver(this)
      onResult(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
    }
  }
  ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
  val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
  val intent = Intent(action).setPackage(context.packageName)
  usb.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, flags))
}

/** USB host bulk transfer: covers USB printers (class 7) and most vendor-specific serial-style devices. */
class UsbTransport(private val context: Context, private val emit: Emitter, private val permissions: () -> Permissions?) {
  private class Conn(
    val connection: UsbDeviceConnection,
    val iface: UsbInterface,
    val output: UsbEndpoint,
    val input: UsbEndpoint?,
    val writer: ExecutorService
  ) {
    @Volatile var open = true
  }

  private val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
  private val conns = ConcurrentHashMap<String, Conn>()

  fun list(): List<Map<String, Any?>> = usb.deviceList.values.map { d ->
    mapOf(
      "name" to d.deviceName,
      "vendorId" to d.vendorId,
      "productId" to d.productId,
      "productName" to runCatching { d.productName }.getOrNull(),
      "manufacturerName" to runCatching { d.manufacturerName }.getOrNull(),
      "deviceClass" to d.deviceClass,
      "hasPermission" to usb.hasPermission(d)
    )
  }

  fun requestPermission(name: String, promise: Promise) {
    val device = usb.deviceList[name] ?: return promise.reject("ERR_USB_DEVICE", "USB device $name not found", null)
    requestUsbPermission(context, device, permissions()) { promise.resolve(it) }
  }

  fun open(id: String, name: String) {
    val device = usb.deviceList[name] ?: throw IllegalArgumentException("USB device $name not found")
    if (!usb.hasPermission(device)) throw SecurityException("No permission for $name. Call requestPermission first.")

    val interfaces = (0 until device.interfaceCount)
      .map { device.getInterface(it) }
      .sortedByDescending { it.interfaceClass == UsbConstants.USB_CLASS_PRINTER }

    for (iface in interfaces) {
      val bulk = (0 until iface.endpointCount)
        .map { iface.getEndpoint(it) }
        .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
      val output = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: continue
      val input = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_IN }

      val connection = usb.openDevice(device) ?: throw IllegalStateException("Could not open $name")
      if (!connection.claimInterface(iface, true)) {
        connection.close()
        throw IllegalStateException("Could not claim interface ${iface.id} on $name")
      }
      val conn = Conn(connection, iface, output, input, Executors.newSingleThreadExecutor())
      conns[id] = conn
      if (input != null) Thread({ readLoop(id, conn, input) }, "device-link-usb-$id").start()
      return
    }
    throw IllegalStateException("$name has no bulk OUT endpoint")
  }

  fun write(id: String, base64: String, promise: Promise) {
    val conn = conns[id] ?: return promise.reject("ERR_USB_NOT_OPEN", "USB connection $id is not open", null)
    val bytes = Base64.decode(base64, Base64.DEFAULT)
    conn.writer.execute {
      var offset = 0
      while (offset < bytes.size) {
        val length = minOf(16 * 1024, bytes.size - offset)
        val sent = conn.connection.bulkTransfer(conn.output, bytes, offset, length, 5_000)
        if (sent < 0) {
          promise.reject("ERR_USB_WRITE", "Bulk transfer failed at byte $offset", null)
          return@execute
        }
        offset += sent
      }
      promise.resolve(null)
    }
  }

  fun close(id: String) {
    conns.remove(id)?.apply {
      open = false
      writer.shutdown()
      runCatching { connection.releaseInterface(iface) }
      connection.close()
    }
  }

  fun closeAll() = conns.keys.toList().forEach(::close)

  private fun readLoop(id: String, conn: Conn, input: UsbEndpoint) {
    val buffer = ByteArray(16 * 1024)
    while (conn.open) {
      val n = conn.connection.bulkTransfer(input, buffer, buffer.size, 500)
      if (n > 0) emit("onUsbData", mapOf("id" to id, "data" to Base64.encodeToString(buffer, 0, n, Base64.NO_WRAP)))
    }
  }
}
