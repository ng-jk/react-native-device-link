import ExpoModulesCore
import Foundation
import Network

/// Bonjour browsing with NWBrowser. Each service type must be listed in NSBonjourServices.
final class MdnsManager {
  private let emit: Emitter
  private let queue = DispatchQueue(label: "device-link.mdns")
  private var browsers: [String: NWBrowser] = [:]
  private var resolvers: [String: NWConnection] = [:]

  init(emit: @escaping Emitter) {
    self.emit = emit
  }

  func start(browseId: String, type: String, promise: Promise) {
    var serviceType = type.hasSuffix(".") ? String(type.dropLast()) : type
    if serviceType.hasSuffix(".local") { serviceType = String(serviceType.dropLast(6)) }

    let browser = NWBrowser(for: .bonjourWithTXTRecord(type: serviceType, domain: "local."), using: NWParameters())
    var settled = false
    browser.stateUpdateHandler = { [weak self] state in
      switch state {
      case .ready, .waiting:
        // .waiting happens while the Local Network prompt is showing; results arrive once allowed.
        if !settled {
          settled = true
          promise.resolve()
        }
      case .failed(let error):
        self?.browsers[browseId] = nil
        browser.cancel()
        if !settled {
          settled = true
          promise.reject("ERR_MDNS", "\(error.localizedDescription). Is \(serviceType) in NSBonjourServices?")
        }
      default:
        break
      }
    }
    browser.browseResultsChangedHandler = { [weak self] _, changes in
      for change in changes {
        switch change {
        case .added(let result):
          self?.resolve(browseId: browseId, type: serviceType, result: result)
        case .removed(let result):
          if case let .service(name, _, _, _) = result.endpoint {
            self?.emit("onServiceLost", ["browseId": browseId, "name": name, "type": serviceType])
          }
        default:
          break
        }
      }
    }
    queue.async {
      self.browsers[browseId] = browser
      browser.start(queue: self.queue)
    }
  }

  func stop(browseId: String) {
    queue.async {
      self.browsers.removeValue(forKey: browseId)?.cancel()
    }
  }

  func stopAll() {
    queue.async {
      self.browsers.values.forEach { $0.cancel() }
      self.browsers.removeAll()
      self.resolvers.values.forEach { $0.cancel() }
      self.resolvers.removeAll()
    }
  }

  /// NWBrowser gives a service endpoint, not an address. Opening a connection resolves it to IPv4:port.
  private func resolve(browseId: String, type: String, result: NWBrowser.Result) {
    guard case let .service(name, _, _, _) = result.endpoint else { return }
    var txt: [String: String] = [:]
    if case let .bonjour(record) = result.metadata {
      txt = record.dictionary
    }

    let parameters: NWParameters = type.hasSuffix("_udp") ? .udp : .tcp
    if let ip = parameters.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options {
      ip.version = .v4
    }
    let connection = NWConnection(to: result.endpoint, using: parameters)
    let key = "\(browseId)|\(name)"
    resolvers.removeValue(forKey: key)?.cancel()
    resolvers[key] = connection

    let finish: (String?, Int?) -> Void = { [weak self] host, port in
      guard let self, self.resolvers[key] === connection else { return }
      self.resolvers[key] = nil
      connection.cancel()
      guard self.browsers[browseId] != nil else { return }
      self.emit("onServiceFound", [
        "browseId": browseId,
        "name": name,
        "type": type,
        "host": host,
        "port": port,
        "txt": txt,
      ])
    }

    connection.stateUpdateHandler = { state in
      switch state {
      case .ready:
        if case let .hostPort(host, port)? = connection.currentPath?.remoteEndpoint {
          finish(MdnsManager.hostString(host), Int(port.rawValue))
        } else {
          finish(nil, nil)
        }
      case .failed, .waiting:
        finish(nil, nil)
      default:
        break
      }
    }
    connection.start(queue: queue)
    queue.asyncAfter(deadline: .now() + 5) { finish(nil, nil) }
  }

  private static func hostString(_ host: NWEndpoint.Host) -> String {
    switch host {
    case .ipv4(let address):
      return "\(address)".components(separatedBy: "%").first ?? "\(address)"
    case .ipv6(let address):
      return "\(address)"
    case .name(let name, _):
      return name
    @unknown default:
      return "\(host)"
    }
  }
}
