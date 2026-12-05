package expo.modules.devicelink

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import androidx.annotation.RequiresApi
import expo.modules.kotlin.Promise
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Joins a device's own access point (cameras, some printers in setup mode) and binds the
 * whole app process to it, so sockets and fetch() go to the device even though it has no internet.
 */
class WifiController(context: Context, private val emit: Emitter) {
  private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
  private var callback: ConnectivityManager.NetworkCallback? = null

  fun join(ssid: String, password: String?, promise: Promise) {
    if (Build.VERSION.SDK_INT < 29) {
      return promise.reject("ERR_UNSUPPORTED", "Joining a Wi-Fi network needs Android 10 or later", null)
    }
    release()
    requestNetwork(ssid, password, promise)
  }

  @RequiresApi(29)
  private fun requestNetwork(ssid: String, password: String?, promise: Promise) {
    val specifier = WifiNetworkSpecifier.Builder()
      .setSsid(ssid)
      .apply { if (!password.isNullOrEmpty()) setWpa2Passphrase(password) }
      .build()
    val request = NetworkRequest.Builder()
      .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
      .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
      .setNetworkSpecifier(specifier)
      .build()
    val settled = AtomicBoolean(false)
    val cb = object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        cm.bindProcessToNetwork(network)
        if (settled.compareAndSet(false, true)) promise.resolve(null)
      }

      override fun onUnavailable() {
        callback = null
        if (settled.compareAndSet(false, true)) {
          promise.reject("ERR_WIFI_UNAVAILABLE", "Could not join $ssid (cancelled or not found)", null)
        }
      }

      override fun onLost(network: Network) {
        cm.bindProcessToNetwork(null)
        emit("onWifiLost", mapOf("ssid" to ssid))
      }
    }
    callback = cb
    cm.requestNetwork(request, cb)
  }

  fun release() {
    callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
    callback = null
    cm.bindProcessToNetwork(null)
  }
}
