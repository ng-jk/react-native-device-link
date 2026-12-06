package expo.modules.devicelink

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * USB Video Class (UVC) camera over Android USB host (transport F).
 *
 * Kotlin does everything the Java USB API allows: finding the camera, parsing its
 * descriptors, negotiating a format with probe/commit and picking the alternate setting.
 * Streaming itself runs in uvc_stream.c, because most UVC cameras use isochronous
 * endpoints and the Java API has no isochronous transfers. MJPEG and YUY2 are supported;
 * every frame leaves here as a JPEG so it can share the Wi-Fi cameras' frame pipeline.
 */
internal class UvcCamera private constructor(
  private val device: UsbDevice,
  private val connection: UsbDeviceConnection,
  private val descriptors: UvcDescriptors,
  private val claimed: List<UsbInterface>
) {
  val deviceName: String get() = device.deviceName

  private val lock = Any()
  private var handle = 0L

  fun info(usb: UsbManager): Map<String, Any?> = describe(device, usb) + ("formats" to descriptors.formats.flatMap { format ->
    format.frames.map { frame ->
      mapOf(
        "format" to format.kind,
        "width" to frame.width,
        "height" to frame.height,
        "fps" to frame.intervals.map { fps(it) }.distinct().sortedDescending()
      )
    }
  })

  /**
   * Streams until [stop] is called, [keepRunning] turns false or the camera fails.
   * Blocks the calling thread. Returns null after a requested stop, else an error message.
   */
  fun stream(
    options: Map<String, Any?>,
    keepRunning: () -> Boolean,
    onJpeg: (ByteArray, Int, Int) -> Unit,
    debug: (String, String, Map<String, Any?>) -> Unit
  ): String? {
    val (format, frame) = choose(
      options["format"] as? String,
      (options["width"] as? Number)?.toInt(),
      (options["height"] as? Number)?.toInt()
    )
    val requestedFps = (options["fps"] as? Number)?.toDouble()
    val interval = frame.intervals.minByOrNull { abs(fps(it) - (requestedFps ?: fps(frame.defaultInterval))) } ?: frame.defaultInterval

    altInterface(0)?.let { connection.setInterface(it) }
    val committed = negotiate(format, frame, interval)
    val actualFormat = descriptors.formats.firstOrNull { it.index == u8(committed, 2) } ?: format
    val actualFrame = actualFormat.frames.firstOrNull { it.index == u8(committed, 3) } ?: frame
    val width = actualFrame.width
    val height = actualFrame.height
    val maxPayload = u32(committed, 22)
    val maxFrame = maxOf(u32(committed, 18), actualFrame.maxFrameBytes, width * height * 2)
    val frameCapacity = (maxFrame + 64 * 1024).coerceAtMost(32 * 1024 * 1024)

    val isoAlts = descriptors.alts.filter { it.iso && it.packetSize > 0 }.sortedBy { it.packetSize }
    val bulk = descriptors.alts.firstOrNull { !it.iso }
    val alt = if (isoAlts.isNotEmpty()) isoAlts.firstOrNull { it.packetSize >= maxPayload } ?: isoAlts.last() else bulk
      ?: throw IllegalStateException("The camera has no streaming endpoint")
    if (alt.alt != 0) {
      val iface = altInterface(alt.alt) ?: throw IllegalStateException("Alternate setting ${alt.alt} not found")
      check(connection.setInterface(iface)) { "Could not select alternate setting ${alt.alt}" }
    }
    val transferSize = if (alt.iso) alt.packetSize else (if (maxPayload > 0) maxPayload else 64 * 1024).coerceIn(512, 2 * 1024 * 1024)
    debug("UVC_NEGOTIATED", "USB camera format committed", mapOf(
      "format" to actualFormat.kind, "width" to width, "height" to height, "fps" to fps(u32(committed, 4).takeIf { it > 0 } ?: interval),
      "maxPayload" to maxPayload, "maxFrame" to maxFrame, "alt" to alt.alt, "endpoint" to alt.endpoint,
      "transfer" to if (alt.iso) "isochronous" else "bulk", "packetSize" to transferSize
    ))

    val created = UvcNative.nativeCreate(
      connection.fileDescriptor, alt.endpoint, alt.iso, transferSize,
      ISO_PACKETS_PER_TRANSFER, if (alt.iso) ISO_TRANSFERS else BULK_TRANSFERS, frameCapacity
    )
    val sink = FrameCallback(actualFormat.kind, width, height, onJpeg)
    val error = try {
      check(created != 0L) { "Could not allocate USB transfer buffers" }
      synchronized(lock) {
        handle = created
        if (!keepRunning()) UvcNative.nativeStop(created)
      }
      UvcNative.nativeRun(created, sink)
    } finally {
      synchronized(lock) {
        handle = 0L
        if (created != 0L) UvcNative.nativeDestroy(created)
      }
      altInterface(0)?.let { runCatching { connection.setInterface(it) } }
    }
    debug("UVC_STOPPED", "USB camera stream ended", mapOf("frames" to sink.frames, "dropped" to sink.dropped, "error" to error))
    return error
  }

  fun stop() = synchronized(lock) { if (handle != 0L) UvcNative.nativeStop(handle) }

  fun close() {
    stop()
    claimed.forEach { runCatching { connection.releaseInterface(it) } }
    connection.close()
  }

  /** Called from native code with one complete UVC frame. Converts it to JPEG. */
  class FrameCallback(
    private val kind: String,
    private val width: Int,
    private val height: Int,
    private val onJpeg: (ByteArray, Int, Int) -> Unit
  ) {
    var frames = 0
    var dropped = 0
    private val output = ByteArrayOutputStream(256 * 1024)

    fun onNativeFrame(data: ByteArray) {
      val jpeg = when (kind) {
        "mjpeg" -> if (data.size > 4 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte()) withHuffmanTables(data) else null
        else -> if (data.size >= width * height * 2) {
          output.reset()
          YuvImage(data, ImageFormat.YUY2, width, height, null).compressToJpeg(Rect(0, 0, width, height), 85, output)
          output.toByteArray()
        } else null
      }
      if (jpeg == null) { dropped++; return }
      frames++
      onJpeg(jpeg, width, height)
    }
  }

  private fun choose(kind: String?, width: Int?, height: Int?): Pair<UvcFormat, UvcFrame> {
    val formats = descriptors.formats.filter { kind == null || it.kind == kind }.filter { it.frames.isNotEmpty() }
    require(formats.isNotEmpty()) { "The camera does not offer ${kind ?: "MJPEG or YUY2"}" }
    // MJPEG first: far less USB bandwidth, and no conversion.
    val ordered = formats.sortedBy { if (it.kind == "mjpeg") 0 else 1 }
    val targetW = width ?: DEFAULT_WIDTH
    val targetH = height ?: DEFAULT_HEIGHT
    val format = ordered.first()
    val pool = if (width != null || height != null) ordered.flatMap { f -> f.frames.map { f to it } } else format.frames.map { format to it }
    return pool.minWith(compareBy({ abs(it.second.width * it.second.height - targetW * targetH) }, { if (it.first.kind == "mjpeg") 0 else 1 }))
  }

  private fun negotiate(format: UvcFormat, frame: UvcFrame, interval: Int): ByteArray {
    val preferred = when {
      descriptors.bcdUvc >= 0x0150 -> 48
      descriptors.bcdUvc >= 0x0110 -> 34
      else -> 26
    }
    val vs = descriptors.vsInterface
    for (length in listOf(preferred, 34, 26).distinct()) {
      val probe = ByteArray(length)
      probe[0] = 1 // bmHint: keep dwFrameInterval
      probe[2] = format.index.toByte()
      probe[3] = frame.index.toByte()
      putU32(probe, 4, interval)
      if (connection.controlTransfer(SET_TYPE, SET_CUR, VS_PROBE, vs, probe, length, 1000) < 0) continue
      val current = ByteArray(length)
      if (connection.controlTransfer(GET_TYPE, GET_CUR, VS_PROBE, vs, current, length, 1000) < 26) continue
      if (connection.controlTransfer(SET_TYPE, SET_CUR, VS_COMMIT, vs, current, length, 1000) < 0) continue
      return current
    }
    throw IllegalStateException("The camera rejected ${format.kind} ${frame.width}x${frame.height} (probe/commit failed)")
  }

  private fun altInterface(alt: Int): UsbInterface? = (0 until device.interfaceCount)
    .map { device.getInterface(it) }
    .firstOrNull { it.id == descriptors.vsInterface && it.alternateSetting == alt }

  companion object {
    private const val DEFAULT_WIDTH = 640
    private const val DEFAULT_HEIGHT = 480
    private const val ISO_PACKETS_PER_TRANSFER = 32
    private const val ISO_TRANSFERS = 16
    private const val BULK_TRANSFERS = 4
    private const val SET_TYPE = 0x21 // class request to an interface, host to device
    private const val GET_TYPE = 0xA1
    private const val SET_CUR = 0x01
    private const val GET_CUR = 0x81
    private const val VS_PROBE = 0x0100
    private const val VS_COMMIT = 0x0200

    private val nativeLoaded: Throwable? by lazy { runCatching { System.loadLibrary("devicelink-uvc") }.exceptionOrNull() }

    fun isUvc(device: UsbDevice): Boolean =
      device.deviceClass == UsbConstants.USB_CLASS_VIDEO ||
        (0 until device.interfaceCount).any { device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO }

    fun describe(device: UsbDevice, usb: UsbManager): Map<String, Any?> = mapOf(
      "name" to device.deviceName,
      "vendorId" to device.vendorId,
      "productId" to device.productId,
      "productName" to runCatching { device.productName }.getOrNull(),
      "manufacturerName" to runCatching { device.manufacturerName }.getOrNull(),
      "hasPermission" to usb.hasPermission(device)
    )

    fun list(context: Context): List<Map<String, Any?>> {
      val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
      return usb.deviceList.values.filter(::isUvc).map { describe(it, usb) }
    }

    fun open(context: Context, name: String): UvcCamera {
      nativeLoaded?.let { throw IllegalStateException("The UVC native library failed to load: ${it.message}", it) }
      val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
      val device = usb.deviceList[name] ?: throw IllegalArgumentException("USB device $name not found")
      require(isUvc(device)) { "$name is not a USB video class camera" }
      if (!usb.hasPermission(device)) throw SecurityException("No permission for $name")
      val connection = usb.openDevice(device) ?: throw IllegalStateException("Could not open $name")
      try {
        val descriptors = UvcDescriptors.parse(connection.rawDescriptors ?: ByteArray(0))
        check(descriptors.vsInterface >= 0) { "$name has no video streaming interface" }
        check(descriptors.formats.any { it.frames.isNotEmpty() }) { "$name offers neither MJPEG nor YUY2 video" }
        val claimed = mutableListOf<UsbInterface>()
        for (index in 0 until device.interfaceCount) {
          val iface = device.getInterface(index)
          if (iface.interfaceClass != UsbConstants.USB_CLASS_VIDEO || iface.alternateSetting != 0) continue
          // force = true detaches the kernel uvcvideo driver where one is bound.
          if (connection.claimInterface(iface, true)) claimed += iface
          else if (iface.id == descriptors.vsInterface) throw IllegalStateException("Could not claim the video streaming interface of $name")
        }
        return UvcCamera(device, connection, descriptors, claimed)
      } catch (error: Throwable) {
        connection.close()
        throw error
      }
    }

    private fun fps(interval: Int): Double = if (interval <= 0) 0.0 else (10_000_000.0 / interval * 100).roundToInt() / 100.0
  }
}

/** JNI entry points in uvc_stream.c. Keep names and signatures in sync with the C side. */
internal object UvcNative {
  @JvmStatic external fun nativeCreate(fd: Int, endpoint: Int, iso: Boolean, packetSize: Int, packetsPerUrb: Int, urbCount: Int, maxFrameBytes: Int): Long
  @JvmStatic external fun nativeRun(handle: Long, callback: UvcCamera.FrameCallback): String?
  @JvmStatic external fun nativeStop(handle: Long)
  @JvmStatic external fun nativeDestroy(handle: Long)
}

internal class UvcFrame(val index: Int, val width: Int, val height: Int, val maxFrameBytes: Int, val defaultInterval: Int, val intervals: List<Int>)
internal class UvcFormat(val index: Int, val kind: String) { val frames = mutableListOf<UvcFrame>() }
internal class UvcAlt(val alt: Int, val endpoint: Int, val iso: Boolean, val packetSize: Int)

internal class UvcDescriptors(
  val bcdUvc: Int,
  val vsInterface: Int,
  val formats: List<UvcFormat>,
  val alts: List<UvcAlt>
) {
  companion object {
    private const val CLASS_VIDEO = 0x0E
    private const val SUBCLASS_CONTROL = 0x01
    private const val SUBCLASS_STREAMING = 0x02

    /** Walks the active configuration's descriptors and keeps what streaming needs. */
    fun parse(raw: ByteArray): UvcDescriptors {
      var interfaceNumber = -1
      var alternate = 0
      var interfaceClass = 0
      var interfaceSubclass = 0
      var controlInterface = -1
      var streamingInterface = -1
      var bcd = 0x0100
      val formats = mutableListOf<UvcFormat>()
      val alts = mutableListOf<UvcAlt>()
      var current: UvcFormat? = null
      var offset = 0
      while (offset + 2 <= raw.size) {
        val length = u8(raw, offset)
        val type = u8(raw, offset + 1)
        if (length < 2 || offset + length > raw.size) break
        val isVideo = interfaceClass == CLASS_VIDEO
        when (type) {
          0x04 -> if (length >= 9) {
            interfaceNumber = u8(raw, offset + 2)
            alternate = u8(raw, offset + 3)
            interfaceClass = u8(raw, offset + 5)
            interfaceSubclass = u8(raw, offset + 6)
            if (interfaceClass == CLASS_VIDEO && interfaceSubclass == SUBCLASS_CONTROL && controlInterface < 0) controlInterface = interfaceNumber
            if (interfaceClass == CLASS_VIDEO && interfaceSubclass == SUBCLASS_STREAMING && streamingInterface < 0) streamingInterface = interfaceNumber
          }
          0x24 -> if (isVideo && interfaceSubclass == SUBCLASS_CONTROL && interfaceNumber == controlInterface) {
            if (u8(raw, offset + 2) == 0x01 && length >= 5) bcd = u16(raw, offset + 3)
          } else if (isVideo && interfaceSubclass == SUBCLASS_STREAMING && interfaceNumber == streamingInterface && length >= 4) {
            when (u8(raw, offset + 2)) {
              0x06 -> current = UvcFormat(u8(raw, offset + 3), "mjpeg").also { formats += it }
              0x04 -> current = if (length >= 21 && String(raw, offset + 5, 4, Charsets.US_ASCII) == "YUY2") {
                UvcFormat(u8(raw, offset + 3), "yuyv").also { formats += it }
              } else null
              0x0A, 0x0C, 0x10, 0x12 -> current = null
              0x05, 0x07 -> current?.let { format ->
                val expected = if (format.kind == "mjpeg") 0x07 else 0x05
                if (u8(raw, offset + 2) == expected && length >= 26) parseFrame(raw, offset, length)?.let { format.frames += it }
              }
            }
          }
          0x05 -> if (isVideo && interfaceSubclass == SUBCLASS_STREAMING && interfaceNumber == streamingInterface && length >= 7) {
            val address = u8(raw, offset + 2)
            val attributes = u8(raw, offset + 3) and 0x03
            val maxPacket = u16(raw, offset + 4)
            if (address and 0x80 != 0 && (attributes == 1 || attributes == 2)) {
              val packet = (maxPacket and 0x7FF) * (((maxPacket shr 11) and 0x03) + 1)
              alts += UvcAlt(alternate, address, attributes == 1, packet)
            }
          }
        }
        offset += length
      }
      return UvcDescriptors(bcd, streamingInterface, formats, alts)
    }

    private fun parseFrame(raw: ByteArray, offset: Int, length: Int): UvcFrame? {
      val index = u8(raw, offset + 3)
      val width = u16(raw, offset + 5)
      val height = u16(raw, offset + 7)
      val maxFrameBytes = u32(raw, offset + 17)
      val defaultInterval = u32(raw, offset + 21)
      val count = u8(raw, offset + 25)
      val intervals = if (count == 0) {
        if (length < 38) listOf(defaultInterval)
        else listOf(u32(raw, offset + 26), defaultInterval, u32(raw, offset + 30)).filter { it > 0 }.distinct()
      } else {
        (0 until count).filter { 26 + it * 4 + 4 <= length }.map { u32(raw, offset + 26 + it * 4) }.filter { it > 0 }
      }
      if (width <= 0 || height <= 0) return null
      return UvcFrame(index, width, height, maxFrameBytes, defaultInterval, intervals.ifEmpty { listOf(defaultInterval) })
    }
  }
}

private fun u8(data: ByteArray, offset: Int): Int = data[offset].toInt() and 0xFF
private fun u16(data: ByteArray, offset: Int): Int = u8(data, offset) or (u8(data, offset + 1) shl 8)
private fun u32(data: ByteArray, offset: Int): Int =
  if (offset + 4 > data.size) 0 else u16(data, offset) or (u16(data, offset + 2) shl 16)

private fun putU32(data: ByteArray, offset: Int, value: Int) {
  for (i in 0 until 4) data[offset + i] = (value shr (8 * i)).toByte()
}

/**
 * Most UVC cameras leave the Huffman tables out of their MJPEG frames and rely on the
 * standard ones (JPEG spec K.3). Android decodes them anyway, but saved snapshots and
 * other decoders need the tables, so this inserts them before the scan when missing.
 */
internal fun withHuffmanTables(jpeg: ByteArray): ByteArray {
  var offset = 2
  while (offset + 4 <= jpeg.size) {
    if (jpeg[offset] != 0xFF.toByte()) return jpeg
    val marker = u8(jpeg, offset + 1)
    when {
      marker == 0xFF -> offset += 1
      marker == 0xC4 -> return jpeg
      marker == 0xDA -> return jpeg.copyOfRange(0, offset) + STANDARD_DHT + jpeg.copyOfRange(offset, jpeg.size)
      marker in 0xD0..0xD7 || marker == 0x01 -> offset += 2
      else -> offset += 2 + ((u8(jpeg, offset + 2) shl 8) or u8(jpeg, offset + 3))
    }
  }
  return jpeg
}

private val STANDARD_DHT: ByteArray by lazy {
  val dcBits = intArrayOf(0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0)
  val dcChromaBits = intArrayOf(0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0)
  val dcValues = IntArray(12) { it }
  val acBits = intArrayOf(0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7d)
  val acValues = intArrayOf(
    0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
    0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xa1, 0x08, 0x23, 0x42, 0xb1, 0xc1, 0x15, 0x52, 0xd1, 0xf0,
    0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a, 0x16, 0x17, 0x18, 0x19, 0x1a, 0x25, 0x26, 0x27, 0x28,
    0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
    0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
    0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
    0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7,
    0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3, 0xc4, 0xc5,
    0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda, 0xe1, 0xe2,
    0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa
  )
  val acChromaBits = intArrayOf(0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 0x77)
  val acChromaValues = intArrayOf(
    0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
    0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91, 0xa1, 0xb1, 0xc1, 0x09, 0x23, 0x33, 0x52, 0xf0,
    0x15, 0x62, 0x72, 0xd1, 0x0a, 0x16, 0x24, 0x34, 0xe1, 0x25, 0xf1, 0x17, 0x18, 0x19, 0x1a, 0x26,
    0x27, 0x28, 0x29, 0x2a, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
    0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
    0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
    0x88, 0x89, 0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5,
    0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3,
    0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda,
    0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa
  )
  val body = ByteArrayOutputStream()
  fun table(id: Int, bits: IntArray, values: IntArray) {
    check(bits.sum() == values.size)
    body.write(id); bits.forEach(body::write); values.forEach(body::write)
  }
  table(0x00, dcBits, dcValues)
  table(0x10, acBits, acValues)
  table(0x01, dcChromaBits, dcValues)
  table(0x11, acChromaBits, acChromaValues)
  val length = body.size() + 2
  byteArrayOf(0xFF.toByte(), 0xC4.toByte(), (length shr 8).toByte(), length.toByte()) + body.toByteArray()
}
