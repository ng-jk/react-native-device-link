package expo.modules.devicelink

import android.util.Base64
import expo.modules.kotlin.Promise
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class TcpManager(private val emit: Emitter) {
  private class Conn(val socket: Socket, val writer: ExecutorService)

  private val conns = ConcurrentHashMap<String, Conn>()
  private val io = Executors.newCachedThreadPool()

  fun connect(id: String, host: String, port: Int, options: TcpOptions, promise: Promise) {
    io.execute {
      var raw: Socket? = null
      val socket: Socket
      try {
        raw = Socket().apply {
          tcpNoDelay = true
          keepAlive = true
          connect(InetSocketAddress(host, port), options.timeoutMs)
        }
        socket = if (options.tls) wrapTls(raw, host, port, options.allowSelfSigned) else raw
      } catch (e: Exception) {
        runCatching { raw?.close() }
        promise.reject("ERR_TCP_CONNECT", e.message ?: "Could not connect to $host:$port", e)
        return@execute
      }
      conns[id] = Conn(socket, Executors.newSingleThreadExecutor())
      promise.resolve(null)
      readLoop(id, socket)
    }
  }

  fun write(id: String, base64: String, promise: Promise) {
    val conn = conns[id] ?: return promise.reject("ERR_TCP_NOT_CONNECTED", "Socket $id is not connected", null)
    val bytes = Base64.decode(base64, Base64.DEFAULT)
    conn.writer.execute {
      try {
        conn.socket.getOutputStream().apply {
          write(bytes)
          flush()
        }
        promise.resolve(null)
      } catch (e: IOException) {
        promise.reject("ERR_TCP_WRITE", e.message ?: "Write failed", e)
      }
    }
  }

  /** Explicit close: no onTcpClose event is sent. */
  fun close(id: String) {
    conns.remove(id)?.let {
      it.writer.shutdown()
      runCatching { it.socket.close() }
    }
  }

  fun closeAll() = conns.keys.toList().forEach(::close)

  private fun readLoop(id: String, socket: Socket) {
    val buffer = ByteArray(16 * 1024)
    var error: String? = null
    try {
      val input = socket.getInputStream()
      while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        emit("onTcpData", mapOf("id" to id, "data" to Base64.encodeToString(buffer, 0, n, Base64.NO_WRAP)))
      }
    } catch (e: IOException) {
      error = e.message ?: "Connection error"
    }
    // Only report if the socket was not closed by close().
    val conn = conns.remove(id) ?: return
    conn.writer.shutdown()
    runCatching { conn.socket.close() }
    emit("onTcpClose", mapOf("id" to id, "error" to error))
  }

  private fun wrapTls(raw: Socket, host: String, port: Int, allowSelfSigned: Boolean): Socket {
    val factory: SSLSocketFactory = if (allowSelfSigned) {
      val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
      })
      SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }.socketFactory
    } else {
      SSLSocketFactory.getDefault() as SSLSocketFactory
    }
    val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
    ssl.startHandshake()
    if (!allowSelfSigned && !HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
      ssl.close()
      throw SSLPeerUnverifiedException("Certificate does not match $host")
    }
    return ssl
  }
}
