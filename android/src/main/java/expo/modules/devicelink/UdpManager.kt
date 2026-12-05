package expo.modules.devicelink

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Base64
import expo.modules.kotlin.Promise
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class UdpManager(context: Context, private val emit: Emitter) {
  private class Entry(
    val socket: DatagramSocket,
    val writer: ExecutorService,
    val lock: WifiManager.MulticastLock?
  )

  private val wifi = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
  private val sockets = ConcurrentHashMap<String, Entry>()

  /** Returns the bound local port. */
  fun bind(id: String, options: UdpOptions): Int {
    val group = options.multicastGroup
    val socket = if (group != null) MulticastSocket(null) else DatagramSocket(null)
    var lock: WifiManager.MulticastLock? = null
    try {
      socket.reuseAddress = options.reuseAddress
      socket.broadcast = options.broadcast
      socket.bind(InetSocketAddress(options.port))
      // Without this lock, many devices drop incoming broadcast/multicast packets.
      if (options.broadcast || group != null) {
        lock = wifi.createMulticastLock("device-link:$id").apply {
          setReferenceCounted(false)
          acquire()
        }
      }
      if (group != null) joinGroup(socket as MulticastSocket, group)
    } catch (e: Exception) {
      socket.close()
      lock?.release()
      throw e
    }
    sockets[id] = Entry(socket, Executors.newSingleThreadExecutor(), lock)
    Thread({ readLoop(id, socket) }, "device-link-udp-$id").start()
    return socket.localPort
  }

  @Suppress("DEPRECATION")
  private fun joinGroup(socket: MulticastSocket, group: String) = socket.joinGroup(InetAddress.getByName(group))

  fun send(id: String, host: String, port: Int, base64: String, promise: Promise) {
    val entry = sockets[id] ?: return promise.reject("ERR_UDP_NOT_BOUND", "Socket $id is not bound", null)
    val bytes = Base64.decode(base64, Base64.DEFAULT)
    entry.writer.execute {
      try {
        entry.socket.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(host), port))
        promise.resolve(null)
      } catch (e: IOException) {
        promise.reject("ERR_UDP_SEND", e.message ?: "Send failed", e)
      }
    }
  }

  fun close(id: String) {
    sockets.remove(id)?.let {
      it.writer.shutdown()
      it.socket.close()
      if (it.lock?.isHeld == true) it.lock.release()
    }
  }

  fun closeAll() = sockets.keys.toList().forEach(::close)

  private fun readLoop(id: String, socket: DatagramSocket) {
    val buffer = ByteArray(65_535)
    while (!socket.isClosed) {
      val packet = DatagramPacket(buffer, buffer.size)
      try {
        socket.receive(packet)
      } catch (e: IOException) {
        break
      }
      emit(
        "onUdpMessage",
        mapOf(
          "id" to id,
          "data" to Base64.encodeToString(packet.data, packet.offset, packet.length, Base64.NO_WRAP),
          "host" to packet.address.hostAddress,
          "port" to packet.port
        )
      )
    }
  }
}
