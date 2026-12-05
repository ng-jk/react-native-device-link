import CoreBluetooth
import ExpoModulesCore
import Foundation

/// CoreBluetooth central. The Bluetooth permission prompt appears the first time BLE is used.
final class BleManager: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
  private let emit: Emitter
  private let queue = DispatchQueue(label: "device-link.ble")
  private var centralStorage: CBCentralManager?
  private var scanServices: [CBUUID]?
  private var powerWaiters: [(Bool) -> Void] = []
  private var peripherals: [UUID: CBPeripheral] = [:]
  private var pendingConnect: [UUID: Promise] = [:]
  private var servicesLeft: [UUID: Int] = [:]
  private var pendingOp: [UUID: Promise] = [:]
  private var writeQueue: [UUID: [(Data, CBCharacteristic, Promise)]] = [:]
  private var userDisconnects: Set<UUID> = []

  init(emit: @escaping Emitter) {
    self.emit = emit
    super.init()
  }

  /// Created lazily so the permission prompt only appears when BLE is actually used.
  private var central: CBCentralManager {
    if let central = centralStorage { return central }
    let central = CBCentralManager(delegate: self, queue: queue)
    centralStorage = central
    return central
  }

  // MARK: Scanning

  func startScan(_ serviceUuids: [String]) {
    queue.async {
      self.scanServices = serviceUuids.map { CBUUID(string: $0) }
      self.scanIfReady()
    }
  }

  func stopScan() {
    queue.async {
      self.scanServices = nil
      if self.centralStorage?.state == .poweredOn { self.centralStorage?.stopScan() }
    }
  }

  private func scanIfReady() {
    guard let services = scanServices, central.state == .poweredOn else { return }
    central.scanForPeripherals(withServices: services.isEmpty ? nil : services)
  }

  // MARK: Connection

  func connect(_ deviceId: String, promise: Promise) {
    queue.async {
      guard let uuid = UUID(uuidString: deviceId) else {
        promise.reject("ERR_BLE_DEVICE", "Invalid device id \(deviceId)")
        return
      }
      self.whenPoweredOn(promise) {
        guard let peripheral = self.peripherals[uuid] ?? self.central.retrievePeripherals(withIdentifiers: [uuid]).first else {
          promise.reject("ERR_BLE_DEVICE", "Unknown device \(deviceId). Scan for it first.")
          return
        }
        self.peripherals[uuid] = peripheral
        peripheral.delegate = self
        self.userDisconnects.remove(uuid)
        self.pendingConnect[uuid] = promise
        self.central.connect(peripheral)
      }
    }
  }

  /// Explicit disconnect: no onBleDisconnect event is sent.
  func disconnect(_ deviceId: String) {
    queue.async {
      guard let uuid = UUID(uuidString: deviceId), let peripheral = self.peripherals[uuid] else { return }
      self.userDisconnects.insert(uuid)
      self.centralStorage?.cancelPeripheralConnection(peripheral)
    }
  }

  func closeAll() {
    queue.async {
      guard let central = self.centralStorage else { return }
      if central.state == .poweredOn { central.stopScan() }
      for peripheral in self.peripherals.values where peripheral.state != .disconnected {
        self.userDisconnects.insert(peripheral.identifier)
        central.cancelPeripheralConnection(peripheral)
      }
    }
  }

  // MARK: GATT operations

  func write(_ deviceId: String, service: String, characteristic: String, base64: String, withResponse: Bool, promise: Promise) {
    queue.async {
      guard case let (peripheral, c)? = self.lookup(deviceId, service, characteristic, promise) else { return }
      guard let data = Data(base64Encoded: base64) else {
        promise.reject("ERR_BLE_WRITE", "Invalid base64 data")
        return
      }
      if withResponse {
        guard self.pendingOp[peripheral.identifier] == nil else {
          promise.reject("ERR_BLE_BUSY", "Another operation is in progress on \(deviceId)")
          return
        }
        self.pendingOp[peripheral.identifier] = promise
        peripheral.writeValue(data, for: c, type: .withResponse)
      } else {
        self.writeQueue[peripheral.identifier, default: []].append((data, c, promise))
        self.drainWrites(peripheral)
      }
    }
  }

  func setNotify(_ deviceId: String, service: String, characteristic: String, enable: Bool, promise: Promise) {
    queue.async {
      guard case let (peripheral, c)? = self.lookup(deviceId, service, characteristic, promise) else { return }
      guard self.pendingOp[peripheral.identifier] == nil else {
        promise.reject("ERR_BLE_BUSY", "Another operation is in progress on \(deviceId)")
        return
      }
      self.pendingOp[peripheral.identifier] = promise
      peripheral.setNotifyValue(enable, for: c)
    }
  }

  private func lookup(_ deviceId: String, _ service: String, _ characteristic: String, _ promise: Promise) -> (CBPeripheral, CBCharacteristic)? {
    guard let uuid = UUID(uuidString: deviceId), let peripheral = peripherals[uuid], peripheral.state == .connected else {
      promise.reject("ERR_BLE_NOT_CONNECTED", "Device \(deviceId) is not connected")
      return nil
    }
    let serviceUuid = CBUUID(string: service)
    let characteristicUuid = CBUUID(string: characteristic)
    guard let c = peripheral.services?
      .first(where: { $0.uuid == serviceUuid })?
      .characteristics?
      .first(where: { $0.uuid == characteristicUuid })
    else {
      promise.reject("ERR_BLE_CHARACTERISTIC", "Characteristic \(characteristic) not found")
      return nil
    }
    return (peripheral, c)
  }

  /// Writes without response are flow-controlled by CoreBluetooth.
  private func drainWrites(_ peripheral: CBPeripheral) {
    let id = peripheral.identifier
    while peripheral.canSendWriteWithoutResponse, var pending = writeQueue[id], !pending.isEmpty {
      let (data, c, promise) = pending.removeFirst()
      writeQueue[id] = pending
      peripheral.writeValue(data, for: c, type: .withoutResponse)
      promise.resolve()
    }
  }

  private func finishOp(_ peripheral: CBPeripheral, _ error: Error?) {
    guard let promise = pendingOp.removeValue(forKey: peripheral.identifier) else { return }
    if let error {
      promise.reject("ERR_BLE_GATT", error.localizedDescription)
    } else {
      promise.resolve()
    }
  }

  private func whenPoweredOn(_ promise: Promise, _ action: @escaping () -> Void) {
    switch central.state {
    case .poweredOn:
      action()
    case .unknown, .resetting:
      powerWaiters.append { ok in
        ok ? action() : promise.reject("ERR_BLE_UNAVAILABLE", "Bluetooth is off or not allowed")
      }
    default:
      promise.reject("ERR_BLE_UNAVAILABLE", "Bluetooth is off or not allowed")
    }
  }

  // MARK: CBCentralManagerDelegate

  func centralManagerDidUpdateState(_ central: CBCentralManager) {
    if central.state != .unknown && central.state != .resetting {
      let waiters = powerWaiters
      powerWaiters = []
      waiters.forEach { $0(central.state == .poweredOn) }
    }
    scanIfReady()
  }

  func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
    peripherals[peripheral.identifier] = peripheral
    emit("onBleDevice", [
      "id": peripheral.identifier.uuidString,
      "name": (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? peripheral.name,
      "rssi": RSSI.intValue,
    ])
  }

  func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
    peripheral.discoverServices(nil)
  }

  func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
    pendingConnect.removeValue(forKey: peripheral.identifier)?
      .reject("ERR_BLE_CONNECT", error?.localizedDescription ?? "Connection failed")
  }

  func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
    let id = peripheral.identifier
    let connecting = pendingConnect.removeValue(forKey: id)
    connecting?.reject("ERR_BLE_CONNECT", error?.localizedDescription ?? "Disconnected while connecting")
    pendingOp.removeValue(forKey: id)?.reject("ERR_BLE_DISCONNECTED", "Device disconnected")
    writeQueue.removeValue(forKey: id)?.forEach { $0.2.reject("ERR_BLE_DISCONNECTED", "Device disconnected") }
    servicesLeft[id] = nil
    let byUser = userDisconnects.remove(id) != nil
    if !byUser && connecting == nil {
      emit("onBleDisconnect", ["deviceId": id.uuidString, "error": error?.localizedDescription])
    }
  }

  // MARK: CBPeripheralDelegate

  func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
    if let error {
      pendingConnect.removeValue(forKey: peripheral.identifier)?.reject("ERR_BLE_CONNECT", error.localizedDescription)
      userDisconnects.insert(peripheral.identifier)
      central.cancelPeripheralConnection(peripheral)
      return
    }
    let services = peripheral.services ?? []
    if services.isEmpty {
      finishConnect(peripheral)
      return
    }
    servicesLeft[peripheral.identifier] = services.count
    services.forEach { peripheral.discoverCharacteristics(nil, for: $0) }
  }

  func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
    let left = (servicesLeft[peripheral.identifier] ?? 1) - 1
    servicesLeft[peripheral.identifier] = left
    if left <= 0 {
      servicesLeft[peripheral.identifier] = nil
      finishConnect(peripheral)
    }
  }

  func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
    finishOp(peripheral, error)
  }

  func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
    finishOp(peripheral, error)
  }

  func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
    guard error == nil, let value = characteristic.value else { return }
    emit("onBleNotify", [
      "deviceId": peripheral.identifier.uuidString,
      "service": characteristic.service?.uuid.uuidString ?? "",
      "characteristic": characteristic.uuid.uuidString,
      "data": value.base64EncodedString(),
    ])
  }

  func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
    drainWrites(peripheral)
  }

  private func finishConnect(_ peripheral: CBPeripheral) {
    guard let promise = pendingConnect.removeValue(forKey: peripheral.identifier) else { return }
    let services: [[String: Any]] = (peripheral.services ?? []).map { service in
      [
        "uuid": service.uuid.uuidString,
        "characteristics": (service.characteristics ?? []).map { c in
          ["uuid": c.uuid.uuidString, "properties": BleManager.properties(c.properties)] as [String: Any]
        },
      ]
    }
    promise.resolve([
      "mtu": peripheral.maximumWriteValueLength(for: .withoutResponse) + 3,
      "services": services,
    ])
  }

  private static func properties(_ p: CBCharacteristicProperties) -> [String] {
    var out: [String] = []
    if p.contains(.read) { out.append("read") }
    if p.contains(.write) { out.append("write") }
    if p.contains(.writeWithoutResponse) { out.append("writeWithoutResponse") }
    if p.contains(.notify) { out.append("notify") }
    if p.contains(.indicate) { out.append("indicate") }
    return out
  }
}
