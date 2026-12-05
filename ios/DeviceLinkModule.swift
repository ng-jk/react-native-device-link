import ExpoModulesCore

typealias Emitter = (String, [String: Any?]) -> Void

struct TcpOptions: Record {
  @Field var tls: Bool = false
  @Field var allowSelfSigned: Bool = false
  @Field var timeoutMs: Int = 10_000
}

struct UdpOptions: Record {
  @Field var port: Int = 0
  @Field var broadcast: Bool = false
  @Field var reuseAddress: Bool = true
  @Field var multicastGroup: String? = nil
}

final class DeviceLinkError: GenericException<String> {
  override var reason: String { param }
}

public class DeviceLinkModule: Module {
  private lazy var emit: Emitter = { [weak self] name, body in
    self?.sendEvent(name, body)
  }
  private lazy var tcp = TcpManager(emit: emit)
  private lazy var udp = UdpManager(emit: emit)
  private lazy var mdns = MdnsManager(emit: emit)
  private lazy var ble = BleManager(emit: emit)
  private lazy var wifi = WifiController()

  public func definition() -> ModuleDefinition {
    Name("DeviceLink")

    Events(
      "onTcpData", "onTcpClose", "onUdpMessage", "onServiceFound", "onServiceLost",
      "onBleDevice", "onBleNotify", "onBleDisconnect", "onUsbData", "onWifiLost"
    )

    // TCP
    AsyncFunction("tcpConnect") { (id: String, host: String, port: Int, options: TcpOptions, promise: Promise) in
      self.tcp.connect(id: id, host: host, port: port, options: options, promise: promise)
    }
    AsyncFunction("tcpWrite") { (id: String, data: String, promise: Promise) in
      self.tcp.write(id: id, base64: data, promise: promise)
    }
    Function("tcpClose") { (id: String) in
      self.tcp.close(id: id)
    }

    // UDP
    AsyncFunction("udpBind") { (id: String, options: UdpOptions) throws -> Int in
      try self.udp.bind(id: id, options: options)
    }
    AsyncFunction("udpSend") { (id: String, host: String, port: Int, data: String, promise: Promise) in
      self.udp.send(id: id, host: host, port: port, base64: data, promise: promise)
    }
    Function("udpClose") { (id: String) in
      self.udp.close(id: id)
    }

    // mDNS
    AsyncFunction("mdnsStart") { (browseId: String, type: String, promise: Promise) in
      self.mdns.start(browseId: browseId, type: type, promise: promise)
    }
    Function("mdnsStop") { (browseId: String) in
      self.mdns.stop(browseId: browseId)
    }

    // BLE
    Function("bleStartScan") { (serviceUuids: [String]) in
      self.ble.startScan(serviceUuids)
    }
    Function("bleStopScan") {
      self.ble.stopScan()
    }
    AsyncFunction("bleConnect") { (deviceId: String, promise: Promise) in
      self.ble.connect(deviceId, promise: promise)
    }
    AsyncFunction("bleWrite") { (deviceId: String, service: String, characteristic: String, data: String, withResponse: Bool, promise: Promise) in
      self.ble.write(deviceId, service: service, characteristic: characteristic, base64: data, withResponse: withResponse, promise: promise)
    }
    AsyncFunction("bleSetNotify") { (deviceId: String, service: String, characteristic: String, enable: Bool, promise: Promise) in
      self.ble.setNotify(deviceId, service: service, characteristic: characteristic, enable: enable, promise: promise)
    }
    Function("bleDisconnect") { (deviceId: String) in
      self.ble.disconnect(deviceId)
    }

    // USB: iOS does not allow generic USB access (MFi accessories only).
    Function("usbList") { () -> [[String: Any]] in
      []
    }
    AsyncFunction("usbRequestPermission") { (_: String) throws -> Bool in
      throw DeviceLinkError("USB is not available on iOS")
    }
    AsyncFunction("usbOpen") { (_: String, _: String) throws in
      throw DeviceLinkError("USB is not available on iOS")
    }
    AsyncFunction("usbWrite") { (_: String, _: String) throws in
      throw DeviceLinkError("USB is not available on iOS")
    }
    Function("usbClose") { (_: String) in }

    // Wi-Fi
    AsyncFunction("wifiJoin") { (ssid: String, password: String?, promise: Promise) in
      self.wifi.join(ssid: ssid, password: password, promise: promise)
    }
    Function("wifiRelease") {
      self.wifi.release()
    }

    View(RtspView.self) {
      Events("onPlayerError")
      Prop("url") { (view: RtspView, url: String?) in
        view.url = url
      }
      Prop("forceTcp") { (view: RtspView, forceTcp: Bool) in
        view.forceTcp = forceTcp
      }
    }

    OnDestroy {
      self.tcp.closeAll()
      self.udp.closeAll()
      self.mdns.stopAll()
      self.ble.closeAll()
    }
  }
}
