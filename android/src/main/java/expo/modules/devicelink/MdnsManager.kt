package expo.modules.devicelink

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import expo.modules.kotlin.Promise
import java.util.concurrent.ConcurrentHashMap

class MdnsManager(context: Context, private val emit: Emitter) {
  private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
  private val browsers = ConcurrentHashMap<String, NsdManager.DiscoveryListener>()

  // NsdManager can only resolve one service at a time before Android 14, so resolve in order.
  private val resolveQueue = ArrayDeque<Triple<String, String, NsdServiceInfo>>()
  private var resolving = false

  fun start(browseId: String, type: String, promise: Promise) {
    // Android wants "_ipp._tcp", not "_ipp._tcp.local."
    val serviceType = type.trimEnd('.').removeSuffix(".local")
    var settled = false
    val listener = object : NsdManager.DiscoveryListener {
      override fun onDiscoveryStarted(regType: String) {
        if (!settled) {
          settled = true
          promise.resolve(null)
        }
      }

      override fun onStartDiscoveryFailed(regType: String, errorCode: Int) {
        browsers.remove(browseId)
        if (!settled) {
          settled = true
          promise.reject("ERR_MDNS", "Could not browse $serviceType (error $errorCode)", null)
        }
      }

      override fun onServiceFound(info: NsdServiceInfo) = enqueueResolve(browseId, serviceType, info)

      override fun onServiceLost(info: NsdServiceInfo) {
        emit("onServiceLost", mapOf("browseId" to browseId, "name" to info.serviceName, "type" to serviceType))
      }

      override fun onDiscoveryStopped(regType: String) {}
      override fun onStopDiscoveryFailed(regType: String, errorCode: Int) {}
    }
    browsers[browseId] = listener
    nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
  }

  fun stop(browseId: String) {
    browsers.remove(browseId)?.let { runCatching { nsd.stopServiceDiscovery(it) } }
  }

  fun stopAll() = browsers.keys.toList().forEach(::stop)

  @Synchronized
  private fun enqueueResolve(browseId: String, type: String, info: NsdServiceInfo) {
    resolveQueue.addLast(Triple(browseId, type, info))
    if (!resolving) resolveNext()
  }

  @Synchronized
  private fun resolveNext() {
    val next = resolveQueue.removeFirstOrNull()
    if (next == null) {
      resolving = false
      return
    }
    resolving = true
    val (browseId, type, info) = next
    @Suppress("DEPRECATION")
    nsd.resolveService(info, object : NsdManager.ResolveListener {
      override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = resolveNext()

      override fun onServiceResolved(resolved: NsdServiceInfo) {
        if (browsers.containsKey(browseId)) {
          @Suppress("DEPRECATION")
          val host = resolved.host?.hostAddress
          emit(
            "onServiceFound",
            mapOf(
              "browseId" to browseId,
              "name" to resolved.serviceName,
              "type" to type,
              "host" to host,
              "port" to resolved.port,
              "txt" to resolved.attributes.mapValues { (_, v) -> v?.toString(Charsets.UTF_8) ?: "" }
            )
          )
        }
        resolveNext()
      }
    })
  }
}
