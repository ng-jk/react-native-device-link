package expo.modules.devicelink

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.kotlin.records.Field
import expo.modules.kotlin.records.Record

typealias Emitter = (String, Map<String, Any?>) -> Unit

class TcpOptions : Record {
  @Field val tls: Boolean = false
  @Field val allowSelfSigned: Boolean = false
  @Field val timeoutMs: Int = 10_000
}

class UdpOptions : Record {
  @Field val port: Int = 0
  @Field val broadcast: Boolean = false
  @Field val reuseAddress: Boolean = true
  @Field val multicastGroup: String? = null
}

class DeviceLinkModule : Module() {
  private val context: Context
    get() = appContext.reactContext?.applicationContext ?: throw Exceptions.ReactContextLost()

  private val emit: Emitter = { name, body -> sendEvent(name, body) }

  private val tcpLazy = lazy { TcpManager(emit) }
  private val udpLazy = lazy { UdpManager(context, emit) }
  private val mdnsLazy = lazy { MdnsManager(context, emit) }
  private val bleLazy = lazy { BleManager(context, emit) }
  private val usbLazy = lazy { UsbTransport(context, emit) { appContext.permissions } }
  private val wifiLazy = lazy { WifiController(context, emit) }

  private val tcp by tcpLazy
  private val udp by udpLazy
  private val mdns by mdnsLazy
  private val ble by bleLazy
  private val usb by usbLazy
  private val wifi by wifiLazy

  override fun definition() = ModuleDefinition {
    Name("DeviceLink")

    Events(
      "onTcpData", "onTcpClose", "onUdpMessage", "onServiceFound", "onServiceLost",
      "onBleDevice", "onBleNotify", "onBleDisconnect", "onUsbData", "onWifiLost"
    )

    // TCP
    AsyncFunction("tcpConnect") { id: String, host: String, port: Int, options: TcpOptions, promise: Promise ->
      tcp.connect(id, host, port, options, promise)
    }
    AsyncFunction("tcpWrite") { id: String, data: String, promise: Promise -> tcp.write(id, data, promise) }
    Function("tcpClose") { id: String -> tcp.close(id) }

    // UDP
    AsyncFunction("udpBind") { id: String, options: UdpOptions -> udp.bind(id, options) }
    AsyncFunction("udpSend") { id: String, host: String, port: Int, data: String, promise: Promise ->
      udp.send(id, host, port, data, promise)
    }
    Function("udpClose") { id: String -> udp.close(id) }

    // mDNS
    AsyncFunction("mdnsStart") { browseId: String, type: String, promise: Promise -> mdns.start(browseId, type, promise) }
    Function("mdnsStop") { browseId: String -> mdns.stop(browseId) }

    // BLE
    Function("bleStartScan") { serviceUuids: List<String> -> ble.startScan(serviceUuids) }
    Function("bleStopScan") { ble.stopScan() }
    AsyncFunction("bleConnect") { deviceId: String, promise: Promise -> ble.connect(deviceId, promise) }
    AsyncFunction("bleWrite") { deviceId: String, service: String, characteristic: String, data: String, withResponse: Boolean, promise: Promise ->
      ble.write(deviceId, service, characteristic, data, withResponse, promise)
    }
    AsyncFunction("bleSetNotify") { deviceId: String, service: String, characteristic: String, enable: Boolean, promise: Promise ->
      ble.setNotify(deviceId, service, characteristic, enable, promise)
    }
    Function("bleDisconnect") { deviceId: String -> ble.disconnect(deviceId) }

    // USB
    Function("usbList") { usb.list() }
    AsyncFunction("usbRequestPermission") { name: String, promise: Promise -> usb.requestPermission(name, promise) }
    AsyncFunction("usbOpen") { id: String, name: String -> usb.open(id, name) }
    AsyncFunction("usbWrite") { id: String, data: String, promise: Promise -> usb.write(id, data, promise) }
    Function("usbClose") { id: String -> usb.close(id) }

    // Wi-Fi
    AsyncFunction("wifiJoin") { ssid: String, password: String?, promise: Promise -> wifi.join(ssid, password, promise) }
    Function("wifiRelease") { wifi.release() }

    View(RtspView::class) {
      Events("onPlayerError")
      Prop("url") { view: RtspView, url: String? -> view.url = url }
      Prop("forceTcp") { view: RtspView, forceTcp: Boolean -> view.forceTcp = forceTcp }
      OnViewDidUpdateProps { view: RtspView -> view.applySource() }
      OnViewDestroys { view: RtspView -> view.release() }
    }

    OnDestroy {
      if (tcpLazy.isInitialized()) tcp.closeAll()
      if (udpLazy.isInitialized()) udp.closeAll()
      if (mdnsLazy.isInitialized()) mdns.stopAll()
      if (bleLazy.isInitialized()) ble.closeAll()
      if (usbLazy.isInitialized()) usb.closeAll()
      if (wifiLazy.isInitialized()) wifi.release()
    }
  }
}
