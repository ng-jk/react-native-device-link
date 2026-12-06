package expo.modules.devicelink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.YuvImage
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import expo.modules.kotlin.Promise
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentSkipListSet
import java.util.concurrent.TimeUnit

class DeviceLinkCameraModule : Module() {
  @Volatile private var state = "idle"
  @Volatile private var host: String? = null
  @Volatile private var port = UAV_PORT
  @Volatile private var controlPort: Int? = null
  @Volatile private var transport = "uav-udp"
  @Volatile private var streamPath = "/"
  @Volatile private var ssid: String? = null
  @Volatile private var message: String? = null
  @Volatile private var running = false

  private var selectedNetwork: Network? = null
  private var networkCallback: ConnectivityManager.NetworkCallback? = null
  private var udpSocket: DatagramSocket? = null
  private var tcpControlSocket: Socket? = null
  private var mrkvVideoSocket: Socket? = null
  private var mrkvButtonServer: ServerSocket? = null
  private var httpConnection: HttpURLConnection? = null
  // MTK family (transport C): 9-byte command channel and hardware button channel.
  @Volatile private var mtkControlSocket: Socket? = null
  @Volatile private var mtkButtonSocket: Socket? = null
  private var streamThread: Thread? = null
  @Volatile private var pendingUavCommand: PendingUavCommand? = null
  private val uavCommandSequence = AtomicInteger(0)
  private val emittedFrameCount = AtomicInteger(0)
  // Bumped to cancel a running port scan; each scan runs while it still matches.
  private val scanGeneration = AtomicInteger(0)
  @Volatile private var recorder: JpegMp4Recorder? = null
  @Volatile private var latestFrameWidth = 640
  @Volatile private var latestFrameHeight = 480
  @Volatile private var latestFrameBytes: ByteArray? = null
  @Volatile private var lastJavaScriptFrameAt = 0L
  // Transport F: USB UVC camera, open between openUsbCameraAsync and disconnectAsync.
  @Volatile private var uvc: UvcCamera? = null

  override fun definition() = ModuleDefinition {
    Name("DeviceLinkCamera")
    Events("onFrame", "onStatus", "onDebug", "onDeviceMessage")
    AsyncFunction("getStatusAsync") { statusMap() }
    AsyncFunction("getActiveWifiAsync") { getActiveWifi() }
    AsyncFunction("connectAsync") { options: Map<String, Any?>, promise: Promise -> connect(options, promise) }
    AsyncFunction("startStreamAsync") { options: Map<String, Any?> -> startStream(options); statusMap() }
    AsyncFunction("stopStreamAsync") { stopStream(); statusMap() }
    AsyncFunction("disconnectAsync") { disconnect(); statusMap() }
    AsyncFunction("sendCommandAsync") { command: Int, channel: Int? -> sendCommand(command, channel ?: 0) }
    AsyncFunction("captureLatestFrameAsync") { captureLatestFrame() }
    AsyncFunction("startRecordingAsync") { options: Map<String, Any?> -> startRecording(options) }
    AsyncFunction("stopRecordingAsync") { stopRecording() }
    AsyncFunction("scanPortsAsync") { options: Map<String, Any?>, promise: Promise -> scanPorts(options, promise) }
    AsyncFunction("sendMtkCommandAsync") { name: String, value: Int?, promise: Promise -> sendMtkCommand(name, value, promise) }
    AsyncFunction("downloadMtkStillsAsync") { options: Map<String, Any?>, promise: Promise -> downloadMtkStills(options, promise) }
    AsyncFunction("listUsbCamerasAsync") { UvcCamera.list(reactContext()) }
    AsyncFunction("openUsbCameraAsync") { name: String, promise: Promise -> openUsbCamera(name, promise) }
    AsyncFunction("startUsbStreamAsync") { options: Map<String, Any?>? -> startUsbStream(options ?: emptyMap()); statusMap() }
    OnDestroy { stopStream(); closeUsbCamera() }
    View(CameraPreviewView::class) {}
  }

  private fun reactContext(): Context = appContext.reactContext ?: throw IllegalStateException("React context is unavailable")

  private fun statusMap(): Map<String, Any> = buildMap {
    put("state", state); message?.let { put("message", it) }
    val camera = uvc
    if (camera != null) { put("transport", "uvc-usb"); put("usbDevice", camera.deviceName); return@buildMap }
    host?.let { put("host", it) }; put("port", port); ssid?.let { put("ssid", it) }; put("transport", transport)
  }

  private fun updateState(next: String, detail: String? = null) {
    state = next; message = detail; sendEvent("onStatus", statusMap())
  }

  private fun getActiveWifi(): Map<String, Any> {
    val manager = reactContext().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val network = selectActiveWifiNetwork(manager, host) ?: return emptyMap()
    selectedNetwork = network
    val localIp = wifiIpv4(manager, network)
    debug("WIFI_INSPECTED", "Resolved the active Wi-Fi transport", details = mapOf("network" to network.toString(), "localIp" to localIp))
    return buildMap {
      put("network", network.toString())
      localIp?.let { put("localIp", it) }
    }
  }

  private fun selectActiveWifiNetwork(manager: ConnectivityManager, preferredHost: String?): Network? {
    val candidates = manager.allNetworks.filter {
      manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }
    val prefix = preferredHost?.substringBeforeLast('.', "")?.takeIf { it.isNotEmpty() }
    return candidates.firstOrNull { network ->
      prefix != null && wifiIpv4(manager, network)?.startsWith("$prefix.") == true
    } ?: candidates.firstOrNull { wifiIpv4(manager, it) != null } ?: candidates.firstOrNull()
  }

  private fun wifiIpv4(manager: ConnectivityManager, network: Network): String? =
    manager.getLinkProperties(network)?.linkAddresses
      ?.map { it.address }
      ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
      ?.hostAddress

  private fun debug(code: String, text: String, level: String = "info", details: Map<String, Any?> = emptyMap(), error: Throwable? = null) {
    val rendered = "$code: $text${if (details.isEmpty()) "" else " $details"}"
    when (level) {
      "error" -> Log.e(DEBUG_TAG, rendered, error)
      "warn" -> Log.w(DEBUG_TAG, rendered)
      else -> Log.i(DEBUG_TAG, rendered)
    }
    runCatching {
      sendEvent("onDebug", buildMap {
        put("timestamp", System.currentTimeMillis().toDouble())
        put("level", level)
        put("code", code)
        put("message", text)
        if (details.isNotEmpty()) put("details", details)
      })
    }
  }

  private fun connect(options: Map<String, Any?>, promise: Promise) {
    host = options["host"] as? String
    port = (options["port"] as? Number)?.toInt() ?: UAV_PORT
    transport = options["transport"] as? String ?: "uav-udp"
    ssid = (options["ssid"] as? String)?.takeIf { it.isNotBlank() }
    val manager = reactContext().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    debug("CONNECT_REQUEST", "Preparing camera network", details = mapOf("host" to host, "port" to port, "transport" to transport, "requestedSsid" to ssid))
    val requestedSsid = ssid
    if (requestedSsid == null) {
      selectedNetwork = selectActiveWifiNetwork(manager, host)
      if (selectedNetwork == null) { debug("WIFI_NOT_FOUND", "No active Wi-Fi network was available", "error"); promise.reject("ERR_WIFI_NOT_CONNECTED", "Connect Android to the camera Wi-Fi network first.", null); return }
      debug("WIFI_SELECTED", "Using active Wi-Fi network", details = mapOf("network" to selectedNetwork.toString()))
      updateState("connected", "Using the currently active Wi-Fi network")
      promise.resolve(statusMap()); return
    }
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) { promise.reject("ERR_WIFI_VERSION", "Programmatic camera Wi-Fi selection requires Android 10 or newer.", null); return }
    updateState("connecting", "Waiting for Wi-Fi approval")
    networkCallback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
    val specifier = WifiNetworkSpecifier.Builder().setSsid(requestedSsid).apply {
      (options["passphrase"] as? String)?.takeIf { it.isNotBlank() }?.let(::setWpa2Passphrase)
    }.build()
    val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(specifier).build()
    val settled = AtomicBoolean(false)
    val callback = object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) { selectedNetwork = network; debug("WIFI_AVAILABLE", "Camera Wi-Fi became available", details = mapOf("network" to network.toString())); updateState("connected", "Camera Wi-Fi connected"); if (settled.compareAndSet(false, true)) promise.resolve(statusMap()) }
      override fun onUnavailable() { debug("WIFI_UNAVAILABLE", "The Wi-Fi request was unavailable or declined", "error"); updateState("error", "The camera Wi-Fi request was unavailable or declined"); if (settled.compareAndSet(false, true)) promise.reject("ERR_WIFI_UNAVAILABLE", message, null) }
      override fun onLost(network: Network) { if (selectedNetwork == network) { debug("WIFI_LOST", "Camera Wi-Fi was lost", "warn", mapOf("network" to network.toString())); selectedNetwork = null; stopStream(); updateState("idle", "Camera Wi-Fi disconnected") } }
    }
    networkCallback = callback
    manager.requestNetwork(request, callback)
  }

  private fun startStream(options: Map<String, Any?>) {
    stopStream()
    host = options["host"] as? String ?: host
    port = (options["port"] as? Number)?.toInt() ?: port
    controlPort = (options["controlPort"] as? Number)?.toInt()
    transport = options["transport"] as? String ?: transport
    streamPath = options["path"] as? String ?: "/"
    val target = host ?: throw IllegalStateException("No camera host is selected")
    debug("STREAM_START", "Starting camera receiver", details = mapOf("host" to target, "port" to port, "controlPort" to controlPort, "transport" to transport, "network" to selectedNetwork.toString()))
    running = true
    streamThread = Thread({
      try {
        when (transport) {
          "rtl-http", "bw36-http" -> receiveBw36(target)
          "mtk-http", "olay-mtk" -> { startMtkControl(target); receiveHttpMjpeg(target, port, "/?.mjpg") }
          "mjpeg-http" -> receiveHttpMjpeg(target, port, streamPath)
          "mrkv-tcp" -> receiveMrkv(target)
          else -> receiveUav(target)
        }
      } catch (error: SocketException) {
        if (running) {
          debug("SOCKET_EXCEPTION", error.message ?: "Camera socket failed", "error", mapOf("exception" to error.javaClass.name), error)
          updateState("error", error.message ?: "Camera socket failed")
        }
      } catch (error: Exception) {
        debug("STREAM_EXCEPTION", error.message ?: "Camera stream failed", "error", mapOf("exception" to error.javaClass.name), error)
        if (running) updateState("error", error.message ?: "Camera stream failed")
      }
    }, "DeviceLinkCam-$transport").apply { isDaemon = true; start() }
  }

  private fun receiveBw36(target: String) {
    updateState("streaming", "Starting the original BW36 control and MJPEG transports")
    val control = Socket()
    selectedNetwork?.bindSocket(control)
    control.connect(InetSocketAddress(target, controlPort ?: BW36_CONTROL_PORT), 2500)
    control.soTimeout = 1500
    tcpControlSocket = control
    val greeting = ByteArray(8)
    runCatching { control.getInputStream().read(greeting) }
    control.getOutputStream().apply { write("start".toByteArray(Charsets.US_ASCII)); flush() }
    receiveHttpMjpeg(target, port, "/")
  }

  private fun receiveHttpMjpeg(target: String, streamPort: Int, path: String) {
    updateState("streaming", "Receiving camera MJPEG")
    val url = URL("http", target, streamPort, path)
    val connection = ((selectedNetwork?.openConnection(url) ?: url.openConnection()) as HttpURLConnection).apply {
      connectTimeout = 3000; readTimeout = 0; useCaches = false; setRequestProperty("Connection", "Keep-Alive")
    }
    httpConnection = connection
    val responseCode = connection.responseCode
    debug("HTTP_CONNECTED", "MJPEG HTTP response received", if (responseCode in 200..299) "info" else "warn", mapOf("url" to url.toString(), "status" to responseCode, "contentType" to connection.contentType))
    connection.inputStream.use { input ->
      val buffer = ByteArray(16 * 1024)
      val frame = ByteArrayOutputStream(512 * 1024)
      var collecting = false
      var previous = -1
      while (running) {
        val count = input.read(buffer)
        if (count < 0) break
        for (index in 0 until count) {
          val current = buffer[index].toInt() and 0xff
          if (!collecting) {
            if (previous == 0xff && current == 0xd8) { frame.reset(); frame.write(0xff); frame.write(0xd8); collecting = true }
          } else {
            frame.write(current)
            if (previous == 0xff && current == 0xd9) { emitFrame(frame.toByteArray()); frame.reset(); collecting = false }
            else if (frame.size() > MAX_FRAME_BYTES) { frame.reset(); collecting = false }
          }
          previous = current
        }
      }
    }
  }

  // MRKV camera protocol, reconstructed from MRKV.exe. The app asks the camera
  // for its model on TCP 40006, requests video on TCP 40005 and reads fixed
  // 4096-byte blocks: MJPEG with a 12-byte header for XM682J models, otherwise
  // a raw Annex-B H.264 stream. The camera reports button presses by
  // connecting to the app on TCP 40004.
  private fun receiveMrkv(target: String) {
    updateState("streaming", "Starting the MRKV camera stream")
    val model = runCatching { queryMrkvModel(target) }.getOrElse { error ->
      debug("MRKV_MODEL_UNAVAILABLE", error.message ?: "Model query failed", "warn", mapOf("host" to target, "port" to (controlPort ?: MRKV_INFO_PORT), "exception" to error.javaClass.name))
      null
    }
    runCatching { startMrkvButtonServer() }.onFailure { error ->
      debug("MRKV_BUTTON_SERVER_FAILED", error.message ?: "Could not listen for camera buttons", "warn", mapOf("port" to MRKV_BUTTON_PORT, "exception" to error.javaClass.name))
    }
    val socket = Socket()
    mrkvVideoSocket = socket
    selectedNetwork?.bindSocket(socket)
    socket.connect(InetSocketAddress(target, port), 3000)
    socket.soTimeout = 5000
    socket.getOutputStream().apply { write(mrkvStartCommand()); flush() }
    debug("MRKV_STREAM_REQUESTED", "Sent the MRKV start-stream command", details = mapOf("host" to target, "port" to port, "model" to model))
    val input = DataInputStream(socket.getInputStream())
    val block = ByteArray(MRKV_BLOCK_BYTES)
    input.readFully(block)
    // MRKV.exe picks the format from the model name; the first block is the
    // fallback when the model query fails.
    val mjpeg = model?.contains("XM682J") ?: isMrkvJpegBlock(block)
    debug("MRKV_FORMAT", "Selected MRKV video format", details = mapOf("model" to model, "format" to if (mjpeg) "mjpeg" else "h264"))
    var lastBacklogLog = SystemClock.elapsedRealtime()
    // Bytes already received but not yet read. A value that keeps growing means
    // the app is processing video slower than the camera sends it.
    fun logBacklog() {
      val now = SystemClock.elapsedRealtime()
      if (now - lastBacklogLog < 2000) return
      lastBacklogLog = now
      debug("MRKV_BACKLOG", "Unread MRKV video bytes", details = mapOf("bytes" to input.available()))
    }
    if (mjpeg) {
      val assembler = MrkvJpegAssembler()
      while (running) {
        assembler.push(block)?.let { jpeg ->
          val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
          BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
          emitFrame(jpeg, bounds.outWidth.takeIf { it > 0 }, bounds.outHeight.takeIf { it > 0 })
        }
        logBacklog()
        // MJPEG blocks carry per-block headers, so they must stay 4096 bytes.
        input.readFully(block)
      }
    } else {
      val decoder = H264JpegDecoder({ jpeg, width, height -> emitFrame(jpeg, width, height) }, { code, text, details -> debug(code, text, details = details) })
      val splitter = AnnexBSplitter(decoder::decode)
      try {
        splitter.push(block, block.size)
        // H.264 is a plain byte stream, so read whatever has arrived instead of
        // waiting for a full 4096-byte block.
        val buffer = ByteArray(64 * 1024)
        while (running) {
          val count = input.read(buffer)
          if (count < 0) throw SocketException("The MRKV camera closed the video connection")
          splitter.push(buffer, count)
          logBacklog()
        }
      } finally {
        decoder.release()
      }
    }
  }

  private fun queryMrkvModel(target: String): String? {
    Socket().use { socket ->
      selectedNetwork?.bindSocket(socket)
      socket.connect(InetSocketAddress(target, controlPort ?: MRKV_INFO_PORT), 2000)
      socket.soTimeout = 2000
      val request = ByteArray(MRKV_INFO_BYTES)
      ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN).putInt(MRKV_INFO_REQUEST)
      socket.getOutputStream().apply { write(request); flush() }
      val reply = ByteArray(MRKV_INFO_BYTES)
      DataInputStream(socket.getInputStream()).readFully(reply)
      val code = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN).getShort(0).toInt() and 0xffff
      if (code != MRKV_INFO_REPLY) return null
      val end = (4 until reply.size).firstOrNull { reply[it] == 0.toByte() } ?: reply.size
      val model = String(reply, 4, end - 4, Charsets.US_ASCII)
      debug("MRKV_MODEL", "MRKV camera reported its model", details = mapOf("host" to target, "model" to model))
      return model
    }
  }

  private fun startMrkvButtonServer() {
    runCatching { mrkvButtonServer?.close() }
    val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(MRKV_BUTTON_PORT)) }
    mrkvButtonServer = server
    debug("MRKV_BUTTON_SERVER", "Listening for MRKV camera buttons", details = mapOf("port" to MRKV_BUTTON_PORT))
    Thread({
      while (!server.isClosed) {
        val client = try { server.accept() } catch (_: Exception) { break }
        try {
          client.soTimeout = 2000
          val message = ByteArray(MRKV_BUTTON_BYTES)
          DataInputStream(client.getInputStream()).readFully(message)
          val command = ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN).getShort(8).toInt() and 0xffff
          debug("MRKV_BUTTON", "MRKV camera button message received", details = mapOf("from" to client.remoteSocketAddress.toString(), "command" to command, "hex" to message.joinToString(" ") { String.format("%02X", it) }))
          sendEvent("onDeviceMessage", mapOf(
            "timestamp" to System.currentTimeMillis().toDouble(),
            "sequence" to 0.0,
            "packetType" to MRKV_BUTTON_PORT,
            "first" to command,
            "second" to (message[6].toInt() and 0xff),
            "third" to (message[7].toInt() and 0xff),
          ))
        } catch (error: Exception) {
          debug("MRKV_BUTTON_READ_FAILED", error.message ?: "Could not read a camera button message", "warn", mapOf("exception" to error.javaClass.name))
        } finally {
          runCatching { client.close() }
        }
      }
    }, "DeviceLinkCam-MrkvButtons").apply { isDaemon = true; start() }
  }

  private fun mrkvStartCommand(): ByteArray {
    val now = Calendar.getInstance()
    return ByteBuffer.allocate(MRKV_START_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
      putInt(MRKV_COMMAND_MAGIC)
      put((now.get(Calendar.YEAR) - 2000).toByte())
      put((now.get(Calendar.MONTH) + 1).toByte())
      put(now.get(Calendar.DAY_OF_MONTH).toByte())
      put(now.get(Calendar.HOUR_OF_DAY).toByte())
      put(now.get(Calendar.MINUTE).toByte())
      put(now.get(Calendar.SECOND).toByte())
      putShort(MRKV_START_STREAM.toShort())
    }.array()
  }

  private fun isMrkvJpegBlock(block: ByteArray): Boolean =
    block[12] == 0xff.toByte() && block[13] == 0xd8.toByte() &&
      (ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN).getShort(10).toInt() and 0xffff) == 1

  // Finds open TCP ports on a camera whose transport is unknown. Runs on its own
  // threads so a long scan does not hold up the module's other async calls.
  private fun scanPorts(options: Map<String, Any?>, promise: Promise) {
    val target = options["host"] as? String ?: host
    if (target == null) { promise.reject("ERR_SCAN_HOST", "No host was given to scan", null); return }
    val firstPort = ((options["startPort"] as? Number)?.toInt() ?: 1).coerceIn(1, 65535)
    val lastPort = ((options["endPort"] as? Number)?.toInt() ?: 65535).coerceIn(firstPort, 65535)
    val timeoutMs = ((options["timeoutMs"] as? Number)?.toInt() ?: 400).coerceIn(50, 5000)
    val total = lastPort - firstPort + 1
    val concurrency = ((options["concurrency"] as? Number)?.toInt() ?: 128).coerceIn(1, 512).coerceAtMost(total)
    val generation = scanGeneration.incrementAndGet()
    val network = selectedNetwork
    Thread({
      try {
        val address = InetAddress.getByName(target)
        val startedAt = SystemClock.elapsedRealtime()
        val nextPort = AtomicInteger(firstPort)
        val scanned = AtomicInteger(0)
        val openPorts = ConcurrentSkipListSet<Int>()
        debug("PORT_SCAN_START", "Scanning TCP ports", details = mapOf("host" to target, "from" to firstPort, "to" to lastPort, "timeoutMs" to timeoutMs, "concurrency" to concurrency, "network" to network.toString()))
        val workers = List(concurrency) { index ->
          Thread({
            while (scanGeneration.get() == generation) {
              val candidate = nextPort.getAndIncrement()
              if (candidate > lastPort) break
              if (isTcpPortOpen(network, address, candidate, timeoutMs)) {
                openPorts.add(candidate)
                debug("PORT_OPEN", "TCP port accepted a connection", details = mapOf("host" to target, "port" to candidate))
              }
              val done = scanned.incrementAndGet()
              if (done % 2000 == 0) debug("PORT_SCAN_PROGRESS", "TCP port scan progress", details = mapOf("host" to target, "scanned" to done, "total" to total, "open" to openPorts.size))
            }
          }, "DeviceLinkCam-PortScan-$index").apply { isDaemon = true; start() }
        }
        workers.forEach { it.join() }
        val cancelled = scanGeneration.get() != generation
        val durationMs = SystemClock.elapsedRealtime() - startedAt
        debug("PORT_SCAN_DONE", if (cancelled) "TCP port scan cancelled" else "TCP port scan finished", details = mapOf("host" to target, "scanned" to scanned.get(), "openPorts" to openPorts.joinToString(","), "durationMs" to durationMs))
        promise.resolve(mapOf("host" to target, "openPorts" to openPorts.toList(), "scanned" to scanned.get(), "cancelled" to cancelled, "durationMs" to durationMs.toDouble()))
      } catch (error: Exception) {
        debug("PORT_SCAN_EXCEPTION", error.message ?: "TCP port scan failed", "error", mapOf("exception" to error.javaClass.name), error)
        promise.reject("ERR_SCAN_FAILED", error.message ?: "TCP port scan failed", error)
      }
    }, "DeviceLinkCam-PortScan").apply { isDaemon = true; start() }
  }

  private fun isTcpPortOpen(network: Network?, address: InetAddress, port: Int, timeoutMs: Int): Boolean {
    val socket = Socket()
    return try {
      network?.bindSocket(socket)
      socket.connect(InetSocketAddress(address, port), timeoutMs)
      true
    } catch (_: Exception) {
      false
    } finally {
      runCatching { socket.close() }
    }
  }

  private fun receiveUav(target: String) {
    val socket = DatagramSocket(null).apply { reuseAddress = true }
    selectedNetwork?.bindSocket(socket)
    socket.bind(InetSocketAddress(UAV_PORT))
    socket.soTimeout = 30
    udpSocket = socket
    val address = InetAddress.getByName(target)
    val packetBytes = ByteArray(65535)
    val frames = mutableMapOf<Long, FragmentedFrame>()
    val deliveredSequences = linkedSetOf<Long>()
    var lastKeepAlive = 0L
    val startedAt = System.currentTimeMillis()
    var packetCount = 0
    var rejectedPacketCount = 0
    var keepAliveCount = 0
    var completedFrameCount = 0
    var duplicateFrameCount = 0
    var controlMessageCount = 0
    var warnedNoPackets = false
    var warnedIncompleteFrame = false
    debug("UDP_BOUND", "Reliable-UDP socket is ready", details = mapOf("local" to socket.localSocketAddress.toString(), "remote" to "$target:$UAV_PORT", "network" to selectedNetwork.toString()))
    updateState("streaming", "Receiving original reliable-UDP camera frames")

    while (running && !socket.isClosed) {
      val now = System.currentTimeMillis()
      if (now - lastKeepAlive >= 100) {
        sendUavKeepAlive(socket, address); lastKeepAlive = now; keepAliveCount += 1
        if (keepAliveCount == 1 || keepAliveCount % 100 == 0) debug("KEEPALIVE_SENT", "UDP keepalive sent", details = mapOf("count" to keepAliveCount, "remote" to "$target:$UAV_PORT"))
      }
      try {
        val packet = DatagramPacket(packetBytes, packetBytes.size)
        socket.receive(packet)
        packetCount += 1
        val packetView = ByteBuffer.wrap(packet.data, packet.offset, packet.length).slice().order(ByteOrder.LITTLE_ENDIAN)
        val magic = if (packet.length >= 1) packet.data[packet.offset].toInt() and 0xff else -1
        val packetType = if (packet.length >= 2) packet.data[packet.offset + 1].toInt() and 0xff else -1
        val declaredLength = if (packet.length >= 4) packetView.getShort(2).toInt() and 0xffff else -1
        val validEnvelope = magic == 0x93 && declaredLength == packet.length
        val validFragment = packet.length >= UAV_HEADER_BYTES && validEnvelope && packetType == UAV_IMAGE_PACKET_TYPE
        val validControl = packet.length >= UAV_CONTROL_HEADER_BYTES + 1 && validEnvelope &&
          (packetType == UAV_CONTROL_PACKET_TYPE || packetType == UAV_BUTTON_PACKET_TYPE)
        if (!validFragment && !validControl) {
          rejectedPacketCount += 1
          // DIAGNOSTIC: dump small unrecognised packets in full so their layout
          // can be identified. The hardware shutter is suspected to arrive as a
          // 13-byte type 4 packet, which neither the image (type 1) nor the
          // control (type 8) path accepts. Remove once identified.
          if (packet.length in 1..64 && rejectedPacketCount <= 40) {
            debug("UDP_PACKET_HEX", "Unrecognised small packet", "warn", mapOf(
              "bytes" to packet.length,
              "type" to packetType,
              "hex" to buildString {
                for (index in 0 until packet.length) {
                  if (index > 0) append(' ')
                  append(String.format("%02X", packet.data[packet.offset + index]))
                }
              }
            ))
          }
        }
        if ((validFragment && (packetCount <= 8 || packetCount % 100 == 0)) || (!validFragment && !validControl && (rejectedPacketCount <= 10 || rejectedPacketCount % 100 == 0))) {
          debug(if (validFragment) "UDP_PACKET" else "UDP_PACKET_REJECTED", if (validFragment) "Camera fragment received" else "Packet did not match a supported image or control header", if (validFragment) "info" else "warn", mapOf("count" to packetCount, "rejectedCount" to rejectedPacketCount, "bytes" to packet.length, "from" to packet.socketAddress.toString(), "magic" to if (magic >= 0) String.format("0x%02X", magic) else "missing", "type" to packetType, "declaredLength" to declaredLength))
        }
        consumeUavControlPacket(packet.data, packet.offset, packet.length)?.let { control ->
          controlMessageCount += 1
          sendUavControlAck(socket, address, control.sequence, control.type)
          debug("MCU_MESSAGE", "Camera hardware control message received", details = mapOf("count" to controlMessageCount, "sequence" to control.sequence, "packetType" to control.type, "first" to control.first, "second" to control.second, "third" to control.third))
          sendEvent("onDeviceMessage", mapOf(
            "timestamp" to System.currentTimeMillis().toDouble(),
            "sequence" to control.sequence.toDouble(),
            "packetType" to control.type,
            "first" to control.first,
            "second" to control.second,
            "third" to control.third,
          ))
        }
        val packetSequence = if (validFragment) packetView.getLong(8) else null
        val packetFragmentCount = if (validFragment) packetView.getInt(36) else null
        val completed = consumeUavPacket(packet.data, packet.offset, packet.length, frames)
        completed?.let { complete ->
          completedFrameCount += 1
          val firstDelivery = deliveredSequences.add(complete.sequence)
          if (firstDelivery) {
            if (completedFrameCount <= 5 || completedFrameCount % 60 == 0) debug("FRAME_COMPLETE", "All UDP fragments reconstructed", details = mapOf("count" to completedFrameCount, "sequence" to complete.sequence, "fragments" to complete.fragmentCount, "jpegBytes" to complete.jpeg.size, "width" to complete.width, "height" to complete.height, "quality" to complete.quality, "startsWithJpeg" to (complete.jpeg.size >= 2 && complete.jpeg[0] == 0xff.toByte() && complete.jpeg[1] == 0xd8.toByte()), "endsWithJpeg" to (complete.jpeg.size >= 2 && complete.jpeg[complete.jpeg.lastIndex - 1] == 0xff.toByte() && complete.jpeg.last() == 0xd9.toByte())))
            emitFrame(complete.jpeg, complete.width, complete.height)
            while (deliveredSequences.size > 16) deliveredSequences.remove(deliveredSequences.first())
          } else {
            duplicateFrameCount += 1
            if (duplicateFrameCount <= 5 || duplicateFrameCount % 60 == 0) debug("DUPLICATE_FRAME_SUPPRESSED", "A retransmitted frame was acknowledged without sending it to JavaScript again", details = mapOf("count" to duplicateFrameCount, "sequence" to complete.sequence))
          }
          frames.keys.removeAll { it < complete.sequence - 4 }
        }
        if (packetSequence != null && packetFragmentCount != null && packetFragmentCount in 1..8192) {
          sendUavAck(socket, address, packetSequence, packetFragmentCount, frames[packetSequence]?.fragments, completed?.sequence == packetSequence)
        }
      } catch (_: SocketTimeoutException) {
        // The timeout drives the 100 ms keepalive used by libuav_jni2.so.
        if (!warnedNoPackets && System.currentTimeMillis() - startedAt >= 2500 && packetCount == 0) {
          warnedNoPackets = true
          debug("NO_UDP_PACKETS", "No camera packets arrived after 2.5 seconds", "warn", mapOf("localPort" to socket.localPort, "remote" to "$target:$UAV_PORT", "keepalives" to keepAliveCount))
        }
        if (!warnedIncompleteFrame && System.currentTimeMillis() - startedAt >= 5000 && packetCount > 0 && completedFrameCount == 0) {
          warnedIncompleteFrame = true
          val newest = frames.maxByOrNull { it.key }?.value
          debug("NO_COMPLETE_FRAME", "Packets arrived but no JPEG frame completed after 5 seconds", "warn", mapOf("packets" to packetCount, "rejected" to rejectedPacketCount, "trackedFrames" to frames.size, "sequence" to newest?.sequence, "receivedFragments" to newest?.fragments?.count { it != null }, "expectedFragments" to newest?.fragmentCount))
        }
      }
    }
  }

  private data class FragmentedFrame(val sequence: Long, val fragmentCount: Int, val totalLength: Int, val width: Int, val height: Int, val quality: Int, val fragments: Array<ByteArray?>)
  private data class CompleteFrame(val sequence: Long, val fragmentCount: Int, val width: Int, val height: Int, val quality: Int, val jpeg: ByteArray)
  private data class UavControlMessage(val sequence: Long, val type: Int, val first: Int, val second: Int, val third: Int)
  private data class PendingUavCommand(val sequence: Int, val payload: ByteArray, val sendsRemaining: Int)

  private fun consumeUavControlPacket(data: ByteArray, offset: Int, length: Int): UavControlMessage? {
    // The hardware button arrives as type 4 with a single payload byte (13 bytes
    // total), while the MCU status message is type 8 with three. Both share the
    // 12-byte header used by handle_mcu_msg_ctlmsg in libuav_jni2.so, so accept
    // either type and read only the payload bytes that are actually present.
    if (length < UAV_CONTROL_HEADER_BYTES + 1 || (data[offset].toInt() and 0xff) != 0x93) return null
    val view = ByteBuffer.wrap(data, offset, length).slice().order(ByteOrder.LITTLE_ENDIAN)
    val type = view.get(1).toInt() and 0xff
    if (type != UAV_CONTROL_PACKET_TYPE && type != UAV_BUTTON_PACKET_TYPE) return null
    if ((view.getShort(2).toInt() and 0xffff) != length) return null
    val payloadLength = view.getShort(8).toInt() and 0xffff
    if (payloadLength < 1 || UAV_CONTROL_HEADER_BYTES + payloadLength > length) return null
    fun payloadByte(index: Int) =
      if (index < payloadLength) view.get(UAV_CONTROL_HEADER_BYTES + index).toInt() and 0xff else 0
    return UavControlMessage(
      sequence = view.getInt(4).toLong() and 0xffffffffL,
      type = type,
      first = payloadByte(0),
      second = payloadByte(1),
      third = payloadByte(2),
    )
  }

  private fun consumeUavPacket(data: ByteArray, offset: Int, length: Int, frames: MutableMap<Long, FragmentedFrame>): CompleteFrame? {
    if (length < UAV_HEADER_BYTES || (data[offset].toInt() and 0xff) != 0x93) return null
    val view = ByteBuffer.wrap(data, offset, length).slice().order(ByteOrder.LITTLE_ENDIAN)
    val declaredLength = view.getShort(2).toInt() and 0xffff
    if (declaredLength != length) return null
    val type = view.get(1).toInt() and 0xff
    if (type != UAV_IMAGE_PACKET_TYPE) return null
    val sequence = view.getLong(8)
    val fragmentIndex = view.getInt(32)
    val fragmentCount = view.getInt(36)
    val totalLength = view.getInt(40)
    val width = view.getShort(44).toInt() and 0xffff
    val height = view.getShort(46).toInt() and 0xffff
    val quality = view.get(48).toInt() and 0xff
    if (fragmentIndex !in 0 until fragmentCount || fragmentCount !in 1..8192 || totalLength !in 1..MAX_FRAME_BYTES) return null
    val expected = if (fragmentIndex == fragmentCount - 1) ((totalLength - 1) % UAV_FRAGMENT_BYTES) + 1 else UAV_FRAGMENT_BYTES
    val available = length - UAV_HEADER_BYTES
    if (available < expected) return null
    val frame = frames.getOrPut(sequence) { FragmentedFrame(sequence, fragmentCount, totalLength, width, height, quality, arrayOfNulls(fragmentCount)) }
    if (frame.fragmentCount != fragmentCount || frame.totalLength != totalLength) { frames.remove(sequence); return null }
    frame.fragments[fragmentIndex] = data.copyOfRange(offset + UAV_HEADER_BYTES, offset + UAV_HEADER_BYTES + expected)
    if (frame.fragments.any { it == null }) return null
    val scan = ByteArrayOutputStream(totalLength)
    frame.fragments.forEach { scan.write(it!!) }
    frames.remove(sequence)
    val scanBytes = scan.toByteArray()
    val jpeg = if (scanBytes.size >= 2 && scanBytes[0] == 0xff.toByte() && scanBytes[1] == 0xd8.toByte()) scanBytes else buildUavJpeg(frame, scanBytes)
    return CompleteFrame(sequence, fragmentCount, width, height, quality, jpeg)
  }

  private fun buildUavJpeg(frame: FragmentedFrame, scan: ByteArray): ByteArray {
    val header = Base64.decode(JPEG_HEADERS[frame.quality] ?: JPEG_HEADERS.getValue(50), Base64.DEFAULT)
    for (index in 0 until header.size - 8) {
      if (header[index] == 0xff.toByte() && header[index + 1] == 0xc0.toByte()) {
        header[index + 5] = (frame.height shr 8).toByte(); header[index + 6] = frame.height.toByte()
        header[index + 7] = (frame.width shr 8).toByte(); header[index + 8] = frame.width.toByte(); break
      }
    }
    return ByteArrayOutputStream(header.size + scan.size + 2).apply { write(header); write(scan); write(0xff); write(0xd9) }.toByteArray()
  }

  private fun sendUavKeepAlive(socket: DatagramSocket, address: InetAddress) {
    val bytes = byteArrayOf(0xef.toByte(), 0x00, 0x04, 0x00)
    socket.send(DatagramPacket(bytes, bytes.size, address, UAV_PORT))
  }

  // Mirrors the acknowledged message's type, so a type 4 button press is acked
  // as type 4. Without an ack the camera keeps retransmitting the same sequence.
  private fun sendUavControlAck(socket: DatagramSocket, address: InetAddress, sequence: Long, type: Int = UAV_CONTROL_PACKET_TYPE) {
    val ack = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
    ack.put(0xef.toByte()); ack.put(type.toByte()); ack.putShort(8.toShort()); ack.putInt(sequence.toInt())
    socket.send(DatagramPacket(ack.array(), ack.capacity(), address, UAV_PORT))
  }

  private fun sendUavAck(socket: DatagramSocket, address: InetAddress, sequence: Long? = null, fragmentCount: Int = 0, fragments: Array<ByteArray?>? = null, completed: Boolean = false) {
    val hasFrame = sequence != null && fragmentCount > 0
    val words = if (hasFrame) (fragmentCount + 31) / 32 else 0
    val length = 32 + if (hasFrame) 16 + words * 4 else 0
    val ack = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
    ack.putShort(0, 0x02ef.toShort()); ack.putShort(2, length.toShort()); ack.putInt(4, 0x01000202); ack.put(8, (if (hasFrame) 1 else 0).toByte())
    pendingUavCommand?.let { command ->
      ack.putInt(12, command.sequence)
      ack.position(16)
      ack.put(command.payload, 0, minOf(command.payload.size, 8))
      pendingUavCommand = if (command.sendsRemaining > 1) command.copy(sendsRemaining = command.sendsRemaining - 1) else null
    }
    if (hasFrame) {
      ack.position(32); ack.putLong(sequence!!); ack.putInt(if (completed) 1 else 0); ack.putInt(16 + words * 4)
      repeat(words) { word ->
        var mask = 0
        repeat(32) { bit ->
          val index = word * 32 + bit
          if (index < fragmentCount && (fragments == null || fragments[index] != null)) mask = mask or (1 shl bit)
        }
        ack.putInt(mask)
      }
    }
    socket.send(DatagramPacket(ack.array(), length, address, UAV_PORT))
  }

  private fun emitFrame(bytes: ByteArray, width: Int? = null, height: Int? = null) {
    width?.let { latestFrameWidth = it }; height?.let { latestFrameHeight = it }
    latestFrameBytes = bytes.copyOf()
    recorder?.offer(bytes)
    CameraFrameHub.publish(bytes)
    val now = SystemClock.elapsedRealtime()
    if (now - lastJavaScriptFrameAt < 80L) return
    lastJavaScriptFrameAt = now
    val count = emittedFrameCount.incrementAndGet()
    if (count <= 5 || count % 60 == 0) debug("FRAME_EMITTED", "JPEG frame sent to JavaScript", details = mapOf("count" to count, "bytes" to bytes.size, "width" to width, "height" to height))
    sendEvent("onFrame", buildMap {
      put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP)); put("timestamp", System.currentTimeMillis().toDouble()); put("bytes", bytes.size)
      width?.let { put("width", it) }; height?.let { put("height", it) }
    })
  }

  private fun stopStream() {
    debug("STREAM_STOP", "Stopping camera receiver", details = mapOf("state" to state, "transport" to transport))
    val previousThread = streamThread
    running = false
    scanGeneration.incrementAndGet()
    udpSocket?.close(); udpSocket = null
    httpConnection?.disconnect(); httpConnection = null
    runCatching { tcpControlSocket?.close() }; tcpControlSocket = null
    runCatching { mrkvVideoSocket?.close() }; mrkvVideoSocket = null
    runCatching { mrkvButtonServer?.close() }; mrkvButtonServer = null
    runCatching { mtkControlSocket?.close() }; mtkControlSocket = null
    runCatching { mtkButtonSocket?.close() }; mtkButtonSocket = null
    uvc?.stop()
    if (previousThread != null && previousThread !== Thread.currentThread()) runCatching { previousThread.join(if (uvc != null) 2000 else 600) }
    streamThread = null
    if (state == "streaming") updateState("connected", "Stream stopped")
  }

  private fun disconnect() {
    stopStream()
    closeUsbCamera()
    val manager = reactContext().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    networkCallback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
    networkCallback = null; selectedNetwork = null; updateState("idle", "Disconnected")
  }

  private fun sendCommand(command: Int, channel: Int) {
    if (isMtk()) {
      // Same light numbering as the other transports: 1 = white, 2 = polarized, 3 = UV.
      val name = when (command) { 1 -> "light-white"; 2 -> "light-polarized"; 3 -> "light-uv"; else -> return }
      writeMtk(mtkPacket(name, null))
      return
    }
    if (transport == "bw36-http" || transport == "rtl-http") {
      // Original RTL SDK: normal (4097) -> led1, UV (4099) -> led2, fallback/off -> led0.
      val value = when (command) { 1 -> "led1"; 3 -> "led2"; 2 -> "led0"; else -> return }
      tcpControlSocket?.getOutputStream()?.apply { write(value.toByteArray(Charsets.US_ASCII)); flush() }
      return
    }
    if (transport != "uav-udp" || command !in 1..3) return
    pendingUavCommand = PendingUavCommand(uavCommandSequence.incrementAndGet(), byteArrayOf(command.toByte()), 8)
    debug("LIGHT_COMMAND", "Queued UAV illumination command", details = mapOf("command" to command, "sequence" to uavCommandSequence.get()))
    val socket = udpSocket ?: return
    val target = host ?: return
    runCatching { sendUavAck(socket, InetAddress.getByName(target)) }
  }

  // ---------------------------------------------------------------------------
  // MTK family (transport C): TCP 8150 commands, TCP 15002 button, HTTP 18196 stills.
  // Not part of the earlier rebuild; written from the protocol notes and untested on hardware.

  private fun isMtk() = transport == "mtk-http" || transport == "olay-mtk"

  private fun startMtkControl(target: String) {
    Thread({
      try {
        val socket = Socket()
        selectedNetwork?.bindSocket(socket)
        socket.connect(InetSocketAddress(target, MTK_COMMAND_PORT), 2500)
        mtkControlSocket = socket
        debug("MTK_CONTROL_CONNECTED", "MTK command channel open", details = mapOf("host" to target, "port" to MTK_COMMAND_PORT))
        writeMtk(mtkPacket("get-status", null))
        val input = DataInputStream(socket.getInputStream())
        val reply = ByteArray(MTK_PACKET_BYTES)
        while (running && !socket.isClosed) {
          input.readFully(reply)
          emitMtkReply(reply)
        }
      } catch (error: Exception) {
        if (running) debug("MTK_CONTROL_FAILED", error.message ?: "MTK command channel failed", "warn", mapOf("exception" to error.javaClass.name))
      }
    }, "DeviceLinkCam-MtkControl").apply { isDaemon = true; start() }

    Thread({
      try {
        val socket = Socket()
        selectedNetwork?.bindSocket(socket)
        socket.connect(InetSocketAddress(target, MTK_BUTTON_PORT), 2500)
        mtkButtonSocket = socket
        debug("MTK_BUTTON_CONNECTED", "MTK button channel open", details = mapOf("host" to target, "port" to MTK_BUTTON_PORT))
        val input = socket.getInputStream()
        while (running && !socket.isClosed) {
          val value = input.read()
          if (value < 0) break
          val pressed = when (value.toChar()) { '1' -> 1; '0' -> 0; else -> continue }
          sendEvent("onDeviceMessage", mapOf(
            "timestamp" to System.currentTimeMillis().toDouble(),
            "sequence" to 0.0,
            "packetType" to MTK_BUTTON_PORT,
            "kind" to if (pressed == 1) "button-down" else "button-up",
            "first" to pressed, "second" to 0, "third" to 0,
          ))
        }
      } catch (error: Exception) {
        if (running) debug("MTK_BUTTON_FAILED", error.message ?: "MTK button channel failed", "warn", mapOf("exception" to error.javaClass.name))
      }
    }, "DeviceLinkCam-MtkButton").apply { isDaemon = true; start() }
  }

  private fun sendMtkCommand(name: String, value: Int?, promise: Promise) {
    val packet = try { mtkPacket(name, value) } catch (error: IllegalArgumentException) {
      promise.reject("ERR_MTK_COMMAND", error.message, error); return
    }
    Thread({
      try {
        writeMtk(packet)
        promise.resolve(packet.joinToString(" ") { String.format("%02X", it) })
      } catch (error: Exception) {
        promise.reject("ERR_MTK_COMMAND", error.message ?: "Could not send the MTK command", error)
      }
    }, "DeviceLinkCam-MtkSend").start()
  }

  @Synchronized private fun writeMtk(packet: ByteArray) {
    val socket = mtkControlSocket ?: throw IllegalStateException("The MTK command channel is not connected. Start an mtk-http stream first.")
    socket.getOutputStream().apply { write(packet); flush() }
    debug("MTK_COMMAND", "Sent MTK command", details = mapOf("hex" to packet.joinToString(" ") { String.format("%02X", it) }))
  }

  private fun emitMtkReply(reply: ByteArray) {
    val b = IntArray(reply.size) { reply[it].toInt() and 0xff }
    val event = mutableMapOf<String, Any?>(
      "timestamp" to System.currentTimeMillis().toDouble(),
      "sequence" to 0.0,
      "packetType" to MTK_COMMAND_PORT,
      "hex" to reply.joinToString(" ") { String.format("%02X", it) },
      "first" to b[2], "second" to b[3], "third" to b[4],
    )
    when {
      b[0] == 0xAA && b[1] == 0x55 && b[2] == 0x06 -> event.putAll(mapOf("kind" to "status", "battery" to b[4], "lightMode" to b[5], "temperature" to b[6]))
      b[0] == 0xBB && b[1] == 0x77 -> event.putAll(mapOf("kind" to "capture-mode", "mode" to b[2], "count" to b[3]))
      b[0] == 0xBB && b[1] == 0x99 && b[2] == 0x60 -> event.putAll(mapOf("kind" to "white-balance", "values" to listOf(b[3], b[4], b[7])))
      else -> event["kind"] = "unknown"
    }
    sendEvent("onDeviceMessage", event)
  }

  /** Builds a 9-byte MTK command. Fixed commands use the documented bytes verbatim. */
  private fun mtkPacket(name: String, value: Int?): ByteArray {
    val fixed = when (name) {
      "capture" -> "AA 55 01 FF FF FF FF FF 24"
      "mode-single" -> "AA 66 01 FF FF FF FF FF D4"
      "mode-three-light" -> "AA 66 02 FF FF FF FF FF 7C"
      "light-white" -> "BB 22 05 01 FF FF FF FF E4"
      "light-polarized" -> "BB 22 05 02 FF FF FF FF 94"
      "light-uv" -> "BB 22 05 03 FF FF FF FF 44"
      "get-status" -> "BB 22 06 FF FF FF FF FF 34"
      "get-capture-mode" -> "AA 77 FF FF FF FF FF FF 24"
      "get-white-balance" -> "AA 99 60 00 00 00 01 FF A4"
      else -> null
    }
    if (fixed != null) return fixed.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    val v = value ?: throw IllegalArgumentException("Command '$name' needs a value")
    require(v in 0..255) { "Value must be 0-255" }
    val body = when (name) {
      "mode-multi" -> intArrayOf(0xAA, 0x66, 0x03, v, 0xFF, 0xFF, 0xFF, 0xFF)
      "set-white-balance" -> intArrayOf(0xAA, 0x99, 0x61, v, 0xFF, 0xFF, 0xFF, 0xFF)
      else -> throw IllegalArgumentException("Unknown MTK command '$name'")
    }
    return ByteArray(MTK_PACKET_BYTES) { if (it < 8) body[it].toByte() else mtkChecksum(body).toByte() }
  }

  /** Low byte of ((sum of bytes 0-7) * 2 + 168) * 88 - 44. */
  private fun mtkChecksum(body: IntArray): Int = (((body.sum() * 2) + 168) * 88 - 44) and 0xff

  /** Downloads the full-resolution stills from HTTP 18196 (GET /HOT/<n>, headers Index and Total). */
  private fun downloadMtkStills(options: Map<String, Any?>, promise: Promise) {
    val target = options["host"] as? String ?: host
    if (target == null) { promise.reject("ERR_MTK_STILLS", "No camera host is selected", null); return }
    val stillsPort = (options["port"] as? Number)?.toInt() ?: MTK_STILLS_PORT
    val first = (options["startIndex"] as? Number)?.toInt() ?: 1
    val limit = ((options["maxImages"] as? Number)?.toInt() ?: 32).coerceIn(1, 256)
    Thread({
      try {
        val directory = File(reactContext().cacheDir, "DeviceLinkCaptures").apply { mkdirs() }
        val results = mutableListOf<Map<String, Any?>>()
        var n = first
        while (results.size < limit) {
          val url = URL("http", target, stillsPort, "/HOT/$n")
          val connection = ((selectedNetwork?.openConnection(url) ?: url.openConnection()) as HttpURLConnection).apply {
            connectTimeout = 3000; readTimeout = 10_000; useCaches = false
          }
          try {
            if (connection.responseCode !in 200..299) break
            val bytes = connection.inputStream.use { it.readBytes() }
            val index = connection.getHeaderField("Index")?.trim()?.toIntOrNull()
            val total = connection.getHeaderField("Total")?.trim()?.toIntOrNull()
            val file = File(directory, "still-${System.currentTimeMillis()}-$n.jpg").apply { writeBytes(bytes) }
            results += mapOf("uri" to android.net.Uri.fromFile(file).toString(), "index" to index, "total" to total, "bytes" to bytes.size)
            debug("MTK_STILL", "Downloaded a camera still", details = mapOf("n" to n, "index" to index, "total" to total, "bytes" to bytes.size))
            if (index == null || total == null || index >= total) break
          } finally {
            connection.disconnect()
          }
          n += 1
        }
        promise.resolve(mapOf("images" to results))
      } catch (error: Exception) {
        promise.reject("ERR_MTK_STILLS", error.message ?: "Could not download stills", error)
      }
    }, "DeviceLinkCam-MtkStills").apply { isDaemon = true; start() }
  }

  private fun captureLatestFrame(): Map<String, Any> {
    val bytes = latestFrameBytes ?: throw IllegalStateException("The camera has not produced a frame yet")
    val directory = File(reactContext().cacheDir, "DeviceLinkCaptures").apply { mkdirs() }
    val file = File(directory, "${if (uvc != null) "usb" else "wifi"}-${System.currentTimeMillis()}.jpg")
    file.writeBytes(bytes)
    debug("PHOTO_CAPTURED", "Saved the latest camera frame", details = mapOf("uri" to file.toURI().toString(), "bytes" to bytes.size))
    return mapOf("uri" to android.net.Uri.fromFile(file).toString(), "width" to latestFrameWidth, "height" to latestFrameHeight)
  }

  // ---------------------------------------------------------------------------
  // Transport F: USB Video Class cameras (Android USB host). See UvcCamera.kt.

  private fun openUsbCamera(name: String, promise: Promise) {
    val context = reactContext()
    val usb = context.getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
    val device = usb.deviceList[name] ?: return promise.reject("ERR_USB_DEVICE", "USB device $name not found", null)
    stopStream()
    closeUsbCamera()
    selectedNetwork = null; host = null
    debug("UVC_OPEN", "Opening USB camera", details = mapOf("device" to name, "vendorId" to device.vendorId, "productId" to device.productId))
    // Also asks for CAMERA first, which Android requires for USB video devices.
    requestUsbPermission(context, device, appContext.permissions) { granted ->
      if (!granted) {
        debug("UVC_PERMISSION_DENIED", "USB permission was denied", "warn", mapOf("device" to name))
        return@requestUsbPermission promise.reject("ERR_USB_PERMISSION", "USB permission for $name was denied (USB cameras also need the CAMERA permission)", null)
      }
      Thread({
        try {
          val camera = UvcCamera.open(context, name)
          uvc = camera
          transport = "uvc-usb"
          val info = camera.info(usb)
          debug("UVC_OPENED", "USB camera opened", details = mapOf("device" to name, "formats" to (info["formats"] as List<*>).size))
          updateState("connected", "USB camera ${info["productName"] ?: name}")
          promise.resolve(info)
        } catch (error: Exception) {
          debug("UVC_OPEN_FAILED", error.message ?: "Could not open the USB camera", "error", mapOf("device" to name), error)
          promise.reject("ERR_UVC_OPEN", error.message ?: "Could not open the USB camera", error)
        }
      }, "DeviceLinkCam-UvcOpen").apply { isDaemon = true; start() }
    }
  }

  private fun startUsbStream(options: Map<String, Any?>) {
    stopStream()
    val camera = uvc ?: throw IllegalStateException("No USB camera is open. Call openUsbCameraAsync first.")
    transport = "uvc-usb"
    running = true
    updateState("streaming", "Starting USB camera")
    streamThread = Thread({
      try {
        val error = camera.stream(
          options,
          keepRunning = { running && uvc === camera },
          onJpeg = { jpeg, width, height -> emitFrame(jpeg, width, height) },
          debug = { code, text, details ->
            debug(code, text, details = details)
            if (code == "UVC_NEGOTIATED" && running) {
              updateState("streaming", "Receiving USB camera ${details["format"]} ${details["width"]}x${details["height"]}")
            }
          }
        )
        if (error != null && running) {
          debug("UVC_STREAM_ERROR", error, "error")
          running = false
          updateState("error", error)
        }
      } catch (error: Exception) {
        debug("UVC_STREAM_EXCEPTION", error.message ?: "USB camera stream failed", "error", mapOf("exception" to error.javaClass.name), error)
        if (running) { running = false; updateState("error", error.message ?: "USB camera stream failed") }
      }
    }, "DeviceLinkCam-uvc-usb").apply { isDaemon = true; start() }
  }

  private fun closeUsbCamera() {
    val camera = uvc ?: return
    uvc = null
    runCatching { camera.close() }
    debug("UVC_CLOSED", "USB camera closed", details = mapOf("device" to camera.deviceName))
  }

  @Synchronized private fun startRecording(options: Map<String, Any?>): Map<String, Any> {
    check(recorder == null) { "A camera video recording is already active" }
    val requestedWidth = (options["width"] as? Number)?.toInt() ?: latestFrameWidth
    val requestedHeight = (options["height"] as? Number)?.toInt() ?: latestFrameHeight
    val width = requestedWidth.coerceAtLeast(2) / 2 * 2
    val height = requestedHeight.coerceAtLeast(2) / 2 * 2
    val fps = ((options["fps"] as? Number)?.toInt() ?: 25).coerceIn(5, 30)
    val directory = File(reactContext().cacheDir, "DeviceLinkVideos").apply { mkdirs() }
    val file = File(directory, "camera_${System.currentTimeMillis()}.mp4")
    recorder = JpegMp4Recorder(file, width, height, fps).also { it.start() }
    debug("VIDEO_RECORD_START", "Recording the incoming camera JPEG stream", details = mapOf("uri" to file.toURI().toString(), "width" to width, "height" to height, "fps" to fps))
    return mapOf("uri" to android.net.Uri.fromFile(file).toString())
  }

  @Synchronized private fun stopRecording(): Map<String, Any> {
    val active = recorder ?: return emptyMap()
    recorder = null
    val file = active.stop()
    debug("VIDEO_RECORD_STOP", "Camera MP4 recording finished", details = mapOf("uri" to file.toURI().toString(), "bytes" to file.length()))
    return mapOf("uri" to android.net.Uri.fromFile(file).toString())
  }

  companion object {
    private const val DEBUG_TAG = "DeviceLinkCamera"
    private const val UAV_PORT = 8800
    private const val MTK_COMMAND_PORT = 8150
    private const val MTK_BUTTON_PORT = 15002
    private const val MTK_STILLS_PORT = 18196
    private const val MTK_PACKET_BYTES = 9
    private const val BW36_CONTROL_PORT = 15006
    private const val MRKV_INFO_PORT = 40006
    private const val MRKV_BUTTON_PORT = 40004
    private const val MRKV_BLOCK_BYTES = 4096
    private const val MRKV_START_BYTES = 12
    private const val MRKV_INFO_BYTES = 60
    private const val MRKV_BUTTON_BYTES = 10
    private const val MRKV_COMMAND_MAGIC = 0x6f5f
    private const val MRKV_START_STREAM = 0x000b
    private const val MRKV_INFO_REQUEST = 0x0002000a
    private const val MRKV_INFO_REPLY = 0x000a
    private const val UAV_HEADER_BYTES = 56
    private const val UAV_CONTROL_HEADER_BYTES = 12
    private const val UAV_IMAGE_PACKET_TYPE = 1
    private const val UAV_CONTROL_PACKET_TYPE = 8
    // Physical button presses on the camera body arrive as this type.
    private const val UAV_BUTTON_PACKET_TYPE = 4
    private const val UAV_FRAGMENT_BYTES = 1024
    private const val MAX_FRAME_BYTES = 8 * 1024 * 1024
    private val JPEG_HEADERS = mapOf(
      5 to "/9j/2wBDAKBueIx4ZKCMgoy0qqC+8P//8Nzc8P//////////////////////////////////////////////////////////2wBDAaq0tPDS8P//////////////////////////////////////////////////////////////////////////////wAARCAFoAoADAREAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwA=",
      10 to "/9j/2wBDAFA3PEY8MlBGQUZaVVBfeMiCeG5uePWvuZHI////////////////////////////////////////////////////2wBDAVVaWnhpeOuCguv/////////////////////////////////////////////////////////////////////////wAARCAFoAoADAREAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwA=",
      25 to "/9j/2wBDACAWGBwYFCAcGhwkIiAmMFA0MCwsMGJGSjpQdGZ6eHJmcG6AkLicgIiuim5woNqirr7EztDOfJri8uDI8LjKzsb/2wBDASIkJDAqMF40NF7GhHCExsbGxsbGxsbGxsbGxsbGxsbGxsbGxsbGxsbGxsbGxsbGxsbGxsbGxsbGxsbGxsbGxsb/wAARCAFoAoADAREAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwA=",
      50 to "/9j/2wBDABALDA4MChAODQ4SERATGCgaGBYWGDEjJR0oOjM9PDkzODdASFxOQERXRTc4UG1RV19iZ2hnPk1xeXBkeFxlZ2P/2wBDARESEhgVGC8aGi9jQjhCY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2P/wAARCAFoAoADAREAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwA=",
      75 to "/9j/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAFoAoADAREAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwA=",
      100 to "/9j/2wBDAAEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQH/2wBDAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQH/wAARCAFoAoADAREAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwA="
    )
  }
}

// Joins MRKV MJPEG blocks. Each 4096-byte block has a 12-byte header: total
// JPEG size at 4, payload length at 8, and 1 at 10 on a frame's first block.
private class MrkvJpegAssembler {
  private var frame: ByteArray? = null
  private var filled = 0

  fun push(block: ByteArray): ByteArray? {
    val view = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
    val total = view.getInt(4)
    val length = (view.getShort(8).toInt() and 0xffff).coerceAtMost(block.size - HEADER_BYTES)
    val first = (view.getShort(10).toInt() and 0xffff) == 1
    if (first && block[HEADER_BYTES] == 0xff.toByte() && block[HEADER_BYTES + 1] == 0xd8.toByte() && total in 1..MAX_JPEG_BYTES) {
      frame = ByteArray(total); filled = 0
    }
    val current = frame ?: return null
    val count = minOf(length, current.size - filled)
    System.arraycopy(block, HEADER_BYTES, current, filled, count)
    filled += count
    if (filled < current.size) return null
    frame = null
    return current
  }

  companion object {
    private const val HEADER_BYTES = 12
    private const val MAX_JPEG_BYTES = 8 * 1024 * 1024
  }
}

// Splits an Annex-B H.264 byte stream on 00 00 01 / 00 00 00 01 start codes.
private class AnnexBSplitter(private val onNal: (ByteArray) -> Unit) {
  private val nal = ByteArrayOutputStream(256 * 1024)
  private var zeros = 0
  private var started = false

  fun push(data: ByteArray, count: Int) {
    for (index in 0 until count) {
      val byte = data[index].toInt() and 0xff
      if (byte == 0) { zeros += 1; continue }
      if (byte == 1 && zeros >= 2) {
        if (started && nal.size() > 0) onNal(nal.toByteArray())
        nal.reset(); started = true; zeros = 0
        continue
      }
      if (started) {
        repeat(zeros) { nal.write(0) }
        nal.write(byte)
        if (nal.size() > MAX_NAL_BYTES) { nal.reset(); started = false }
      }
      zeros = 0
    }
  }

  companion object {
    private const val MAX_NAL_BYTES = 8 * 1024 * 1024
  }
}

// Decodes H.264 NAL units with MediaCodec and re-encodes pictures as JPEG,
// because the preview, stills and recorder all consume JPEG frames. Input,
// output and JPEG encoding run on separate threads so a slow JPEG encode never
// stalls the network read; pictures that arrive while the encoder is busy are
// dropped, which keeps the preview live instead of falling further behind.
private class H264JpegDecoder(
  private val onFrame: (ByteArray, Int, Int) -> Unit,
  private val onDebug: (String, String, Map<String, Any?>) -> Unit,
) {
  @Volatile private var codec: MediaCodec? = null
  @Volatile private var releasing = false
  private var outputThread: Thread? = null
  private var sps: ByteArray? = null
  private var pps: ByteArray? = null
  private var presentationUs = 0L
  private val encoderBusy = AtomicBoolean(false)
  private val encoder = Executors.newSingleThreadExecutor { task -> Thread(task, "DeviceLinkCam-JpegEncoder").apply { isDaemon = true } }
  private val decodedCount = AtomicInteger(0)
  private val droppedCount = AtomicInteger(0)
  private val encodedCount = AtomicInteger(0)
  @Volatile private var copyMsTotal = 0L
  @Volatile private var encodeMsTotal = 0L

  fun decode(nal: ByteArray) {
    if (nal.isEmpty() || releasing) return
    val type = nal[0].toInt() and 0x1f
    val active = codec ?: run {
      if (type == 7) sps = nal
      if (type == 8) pps = nal
      val parameterSet = sps ?: return
      val pictureSet = pps ?: return
      start(parameterSet, pictureSet)
      return
    }
    var index = -1
    for (attempt in 0 until 50) {
      index = active.dequeueInputBuffer(10_000)
      if (index >= 0) break
    }
    if (index < 0) {
      onDebug("H264_INPUT_STALLED", "Decoder had no free input buffer for 500 ms", mapOf("bytes" to nal.size))
      return
    }
    val input = active.getInputBuffer(index) ?: return
    input.clear()
    if (input.remaining() < START_CODE.size + nal.size) {
      active.queueInputBuffer(index, 0, 0, presentationUs, 0)
      onDebug("H264_NAL_TOO_LARGE", "Dropped a NAL unit larger than the decoder input buffer", mapOf("bytes" to nal.size, "capacity" to input.remaining()))
      return
    }
    input.put(START_CODE); input.put(nal)
    active.queueInputBuffer(index, 0, START_CODE.size + nal.size, presentationUs, 0)
    presentationUs += 33_333
  }

  fun release() {
    releasing = true
    outputThread?.let { runCatching { it.join(500) } }
    outputThread = null
    runCatching { codec?.stop() }
    runCatching { codec?.release() }
    codec = null
    encoder.shutdownNow()
  }

  private fun start(parameterSet: ByteArray, pictureSet: ByteArray) {
    val created = MediaCodec.createDecoderByType(MIME_TYPE)
    val lowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
      created.codecInfo.getCapabilitiesForType(MIME_TYPE).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
    val format = MediaFormat.createVideoFormat(MIME_TYPE, 1920, 1080).apply {
      setByteBuffer("csd-0", ByteBuffer.wrap(START_CODE + parameterSet))
      setByteBuffer("csd-1", ByteBuffer.wrap(START_CODE + pictureSet))
      setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
      // 0 = realtime priority.
      setInteger(MediaFormat.KEY_PRIORITY, 0)
      if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
    }
    created.configure(format, null, null, 0)
    created.start()
    codec = created
    outputThread = Thread({ drainLoop(created) }, "DeviceLinkCam-H264Output").apply { isDaemon = true; start() }
    onDebug("H264_DECODER_STARTED", "H.264 decoder configured from SPS/PPS", mapOf("codec" to created.name, "lowLatency" to lowLatency, "spsBytes" to parameterSet.size, "ppsBytes" to pictureSet.size))
  }

  private fun drainLoop(active: MediaCodec) {
    val info = MediaCodec.BufferInfo()
    while (!releasing) {
      val index = try { active.dequeueOutputBuffer(info, 10_000) } catch (_: IllegalStateException) { break }
      if (index < 0) continue
      try {
        if (info.size > 0) handlePicture(active, index)
      } finally {
        runCatching { active.releaseOutputBuffer(index, false) }
      }
    }
  }

  private fun handlePicture(active: MediaCodec, index: Int) {
    val decoded = decodedCount.incrementAndGet()
    if (!encoderBusy.compareAndSet(false, true)) {
      droppedCount.incrementAndGet()
      return
    }
    val copied = try {
      active.getOutputImage(index)?.let { image ->
        try {
          val copyStart = SystemClock.elapsedRealtime()
          val nv21 = imageToNv21(image)
          copyMsTotal += SystemClock.elapsedRealtime() - copyStart
          Triple(nv21, Pair(image.width, image.height), android.graphics.Rect(image.cropRect))
        } finally {
          image.close()
        }
      }
    } catch (error: Exception) {
      null
    }
    if (copied == null) { encoderBusy.set(false); return }
    val (nv21, size, crop) = copied
    encoder.execute {
      try {
        val encodeStart = SystemClock.elapsedRealtime()
        val jpeg = ByteArrayOutputStream(256 * 1024)
        YuvImage(nv21, ImageFormat.NV21, size.first, size.second, null).compressToJpeg(crop, JPEG_QUALITY, jpeg)
        encodeMsTotal += SystemClock.elapsedRealtime() - encodeStart
        onFrame(jpeg.toByteArray(), crop.width(), crop.height())
        val encoded = encodedCount.incrementAndGet()
        if (encoded % 60 == 0) {
          onDebug("H264_PIPELINE", "H.264 to JPEG pipeline timing", mapOf(
            "decoded" to decoded,
            "encoded" to encoded,
            "dropped" to droppedCount.get(),
            "avgCopyMs" to copyMsTotal / encoded,
            "avgJpegMs" to encodeMsTotal / encoded,
            "width" to crop.width(),
            "height" to crop.height(),
          ))
        }
      } finally {
        encoderBusy.set(false)
      }
    }
  }

  private fun imageToNv21(image: Image): ByteArray {
    val width = image.width
    val height = image.height
    val nv21 = ByteArray(width * height * 3 / 2)
    val luma = image.planes[0]
    val lumaBuffer = luma.buffer
    for (row in 0 until height) {
      if (luma.pixelStride == 1) {
        lumaBuffer.position(row * luma.rowStride)
        lumaBuffer.get(nv21, row * width, width)
      } else {
        for (column in 0 until width) nv21[row * width + column] = lumaBuffer.get(row * luma.rowStride + column * luma.pixelStride)
      }
    }
    val u = image.planes[1]
    val v = image.planes[2]
    val chromaRowBytes = width / 2 * 2
    if (u.pixelStride == 2 && v.pixelStride == 2 && u.rowStride == v.rowStride) {
      // Semi-planar output: the V plane is interleaved V,U,V,U, which is NV21's
      // chroma order, so each row can be copied in one call. The row's final U
      // byte can lie past the V buffer's end, so it is read from the U plane.
      val vBuffer = v.buffer
      for (row in 0 until height / 2) {
        val start = row * v.rowStride
        val offset = width * height + row * chromaRowBytes
        val available = minOf(chromaRowBytes, vBuffer.limit() - start)
        vBuffer.position(start)
        vBuffer.get(nv21, offset, available)
        if (available < chromaRowBytes) nv21[offset + chromaRowBytes - 1] = u.buffer.get(start + chromaRowBytes - 2)
      }
    } else {
      var output = width * height
      for (row in 0 until height / 2) {
        for (column in 0 until width / 2) {
          nv21[output++] = v.buffer.get(row * v.rowStride + column * v.pixelStride)
          nv21[output++] = u.buffer.get(row * u.rowStride + column * u.pixelStride)
        }
      }
    }
    return nv21
  }

  companion object {
    private const val MIME_TYPE = "video/avc"
    private const val JPEG_QUALITY = 85
    private val START_CODE = byteArrayOf(0, 0, 0, 1)
  }
}

private class JpegMp4Recorder(
  private val file: File,
  private val width: Int,
  private val height: Int,
  private val fps: Int,
) {
  private data class Frame(val jpeg: ByteArray, val timestampNs: Long)

  private val frames = ArrayBlockingQueue<Frame>(3)
  private val accepting = AtomicBoolean(true)
  @Volatile private var failure: Throwable? = null
  private val worker = Thread({ encodeLoop() }, "DeviceLinkCam-Mp4Encoder").apply { isDaemon = true }

  fun start() = worker.start()

  fun offer(jpeg: ByteArray) {
    if (!accepting.get()) return
    frames.offer(Frame(jpeg.copyOf(), System.nanoTime()))
  }

  fun stop(): File {
    accepting.set(false)
    worker.join(10_000)
    check(!worker.isAlive) { "Timed out while finishing camera video" }
    failure?.let { throw IllegalStateException("Camera video encoder failed", it) }
    return file
  }

  private fun encodeLoop() {
    var codec: MediaCodec? = null
    var muxer: MediaMuxer? = null
    var muxerStarted = false
    var trackIndex = -1
    try {
      val encoder = MediaCodec.createEncoderByType(MIME_TYPE)
      codec = encoder
      val supported = encoder.codecInfo.getCapabilitiesForType(MIME_TYPE).colorFormats
      val colorFormat = when {
        supported.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        supported.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        supported.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        else -> throw IllegalStateException("No YUV420 H.264 encoder is available")
      }
      val planar = colorFormat != MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
      val format = MediaFormat.createVideoFormat(MIME_TYPE, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
        // RecordHandler in the original APK configures the camera encoder at 10 Mbps.
        setInteger(MediaFormat.KEY_BIT_RATE, 10_000_000)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
      }
      encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      encoder.start()
      val writer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
      muxer = writer

      val info = MediaCodec.BufferInfo()
      var firstTimestampNs = -1L
      var lastPresentationUs = -1L
      while (accepting.get() || frames.isNotEmpty()) {
        val frame = frames.poll(100, TimeUnit.MILLISECONDS)
        if (frame == null) {
          val result = drain(encoder, writer, info, false, muxerStarted, trackIndex)
          muxerStarted = result.first; trackIndex = result.second
          continue
        }
        if (firstTimestampNs < 0) firstTimestampNs = frame.timestampNs
        val presentationUs = ((frame.timestampNs - firstTimestampNs) / 1_000L).coerceAtLeast(lastPresentationUs + 1_000L)
        val inputIndex = encoder.dequeueInputBuffer(10_000)
        if (inputIndex >= 0) {
          val yuv = jpegToYuv(frame.jpeg, planar)
          val input = checkNotNull(encoder.getInputBuffer(inputIndex)) { "H.264 input buffer is unavailable" }
          input.clear()
          check(input.remaining() >= yuv.size) { "H.264 input buffer is too small for a $width x $height frame" }
          input.put(yuv)
          encoder.queueInputBuffer(inputIndex, 0, yuv.size, presentationUs, 0)
          lastPresentationUs = presentationUs
        }
        val result = drain(encoder, writer, info, false, muxerStarted, trackIndex)
        muxerStarted = result.first; trackIndex = result.second
      }

      var eosQueued = false
      while (!eosQueued) {
        val inputIndex = encoder.dequeueInputBuffer(10_000)
        if (inputIndex >= 0) {
          encoder.queueInputBuffer(inputIndex, 0, 0, (lastPresentationUs + 1_000L).coerceAtLeast(0), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
          eosQueued = true
        }
      }
      val result = drain(encoder, writer, info, true, muxerStarted, trackIndex)
      muxerStarted = result.first
    } catch (error: Throwable) {
      failure = error
    } finally {
      runCatching { codec?.stop() }
      runCatching { codec?.release() }
      if (muxerStarted) runCatching { muxer?.stop() }
      runCatching { muxer?.release() }
    }
  }

  private fun drain(
    codec: MediaCodec,
    muxer: MediaMuxer,
    info: MediaCodec.BufferInfo,
    endOfStream: Boolean,
    initiallyStarted: Boolean,
    initialTrackIndex: Int,
  ): Pair<Boolean, Int> {
    var started = initiallyStarted
    var track = initialTrackIndex
    var idleCount = 0
    while (true) {
      val outputIndex = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
      when {
        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
          if (!endOfStream || ++idleCount > 100) return started to track
        }
        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
          check(!started) { "H.264 output format changed twice" }
          track = muxer.addTrack(codec.outputFormat)
          muxer.start()
          started = true
        }
        outputIndex >= 0 -> {
          val output = codec.getOutputBuffer(outputIndex)
          if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
          if (info.size > 0 && started && output != null) {
            output.position(info.offset)
            output.limit(info.offset + info.size)
            muxer.writeSampleData(track, output, info)
          }
          val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
          codec.releaseOutputBuffer(outputIndex, false)
          if (eos) return started to track
        }
      }
    }
  }

  private fun jpegToYuv(jpeg: ByteArray, planar: Boolean): ByteArray {
    val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: throw IllegalArgumentException("Camera JPEG could not be decoded for recording")
    val bitmap = if (decoded.width == width && decoded.height == height) decoded else Bitmap.createScaledBitmap(decoded, width, height, true)
    val pixels = IntArray(width * height)
    bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
    val output = ByteArray(width * height * 3 / 2)
    val frameSize = width * height
    var yIndex = 0
    var uIndex = frameSize
    var vIndex = frameSize + frameSize / 4
    var uvIndex = frameSize
    for (row in 0 until height) {
      for (column in 0 until width) {
        val color = pixels[row * width + column]
        val r = color shr 16 and 0xff
        val g = color shr 8 and 0xff
        val b = color and 0xff
        output[yIndex++] = clampByte(((66 * r + 129 * g + 25 * b + 128) shr 8) + 16)
        if (row % 2 == 0 && column % 2 == 0) {
          val u = clampByte(((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128)
          val v = clampByte(((112 * r - 94 * g - 18 * b + 128) shr 8) + 128)
          if (planar) {
            output[uIndex++] = u
            output[vIndex++] = v
          } else {
            output[uvIndex++] = u
            output[uvIndex++] = v
          }
        }
      }
    }
    if (bitmap !== decoded) bitmap.recycle()
    decoded.recycle()
    return output
  }

  private fun clampByte(value: Int): Byte = value.coerceIn(0, 255).toByte()

  companion object {
    private const val MIME_TYPE = "video/avc"
  }
}
