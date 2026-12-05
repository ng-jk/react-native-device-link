import ExpoModulesCore
import Foundation
import Network

final class TcpManager {
  private let emit: Emitter
  private let queue = DispatchQueue(label: "device-link.tcp")
  private var connections: [String: NWConnection] = [:]

  init(emit: @escaping Emitter) {
    self.emit = emit
  }

  func connect(id: String, host: String, port: Int, options: TcpOptions, promise: Promise) {
    guard let nwPort = NWEndpoint.Port(rawValue: UInt16(clamping: port)), port > 0 else {
      promise.reject("ERR_TCP_CONNECT", "Invalid port \(port)")
      return
    }
    let tcpOptions = NWProtocolTCP.Options()
    tcpOptions.noDelay = true
    tcpOptions.enableKeepalive = true
    tcpOptions.connectionTimeout = max(1, options.timeoutMs / 1000)

    var tlsOptions: NWProtocolTLS.Options?
    if options.tls {
      let tls = NWProtocolTLS.Options()
      if options.allowSelfSigned {
        sec_protocol_options_set_verify_block(tls.securityProtocolOptions, { _, _, complete in
          complete(true)
        }, queue)
      }
      tlsOptions = tls
    }

    let connection = NWConnection(
      host: NWEndpoint.Host(host),
      port: nwPort,
      using: NWParameters(tls: tlsOptions, tcp: tcpOptions)
    )
    var settled = false
    let fail: (String) -> Void = { [weak self] message in
      guard !settled else { return }
      settled = true
      self?.connections[id] = nil
      connection.cancel()
      promise.reject("ERR_TCP_CONNECT", message)
    }

    connection.stateUpdateHandler = { [weak self] state in
      switch state {
      case .ready:
        guard !settled else { return }
        settled = true
        promise.resolve()
        self?.receive(id: id, connection: connection)
      case .waiting(let error):
        // e.g. connection refused or no route: treat as a failed connect.
        fail(error.localizedDescription)
      case .failed(let error):
        if settled {
          self?.remoteClosed(id: id, error: error.localizedDescription)
        } else {
          fail(error.localizedDescription)
        }
      default:
        break
      }
    }

    queue.async {
      self.connections[id] = connection
      connection.start(queue: self.queue)
    }
  }

  func write(id: String, base64: String, promise: Promise) {
    queue.async {
      guard let connection = self.connections[id] else {
        promise.reject("ERR_TCP_NOT_CONNECTED", "Socket \(id) is not connected")
        return
      }
      guard let data = Data(base64Encoded: base64) else {
        promise.reject("ERR_TCP_WRITE", "Invalid base64 data")
        return
      }
      connection.send(content: data, completion: .contentProcessed { error in
        if let error {
          promise.reject("ERR_TCP_WRITE", error.localizedDescription)
        } else {
          promise.resolve()
        }
      })
    }
  }

  /// Explicit close: no onTcpClose event is sent.
  func close(id: String) {
    queue.async {
      self.connections.removeValue(forKey: id)?.cancel()
    }
  }

  func closeAll() {
    queue.async {
      self.connections.values.forEach { $0.cancel() }
      self.connections.removeAll()
    }
  }

  private func receive(id: String, connection: NWConnection) {
    connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, isComplete, error in
      guard let self else { return }
      if let data, !data.isEmpty {
        self.emit("onTcpData", ["id": id, "data": data.base64EncodedString()])
      }
      if let error {
        self.remoteClosed(id: id, error: error.localizedDescription)
      } else if isComplete {
        self.remoteClosed(id: id, error: nil)
      } else {
        self.receive(id: id, connection: connection)
      }
    }
  }

  /// Runs on `queue`. Only reports if the socket was not closed by close().
  private func remoteClosed(id: String, error: String?) {
    guard let connection = connections.removeValue(forKey: id) else { return }
    connection.cancel()
    emit("onTcpClose", ["id": id, "error": error])
  }
}
