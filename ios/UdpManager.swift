import Darwin
import ExpoModulesCore
import Foundation

/// UDP uses BSD sockets because Network.framework cannot broadcast or receive from any sender
/// on a bound port. Broadcast/multicast on iOS 14+ needs com.apple.developer.networking.multicast.
final class UdpManager {
  private let emit: Emitter
  private let queue = DispatchQueue(label: "device-link.udp")
  private var sockets: [String: UdpSocket] = [:]

  init(emit: @escaping Emitter) {
    self.emit = emit
  }

  func bind(id: String, options: UdpOptions) throws -> Int {
    let socket = try UdpSocket(
      port: UInt16(clamping: options.port),
      broadcast: options.broadcast,
      reuseAddress: options.reuseAddress,
      multicastGroup: options.multicastGroup,
      queue: queue
    ) { [weak self] data, host, port in
      self?.emit("onUdpMessage", ["id": id, "data": data.base64EncodedString(), "host": host, "port": Int(port)])
    }
    queue.sync { sockets[id] = socket }
    return Int(socket.localPort)
  }

  func send(id: String, host: String, port: Int, base64: String, promise: Promise) {
    queue.async {
      guard let socket = self.sockets[id] else {
        promise.reject("ERR_UDP_NOT_BOUND", "Socket \(id) is not bound")
        return
      }
      guard let data = Data(base64Encoded: base64) else {
        promise.reject("ERR_UDP_SEND", "Invalid base64 data")
        return
      }
      do {
        try socket.send(data, to: host, port: UInt16(clamping: port))
        promise.resolve()
      } catch {
        promise.reject("ERR_UDP_SEND", error.localizedDescription)
      }
    }
  }

  func close(id: String) {
    queue.async {
      self.sockets.removeValue(forKey: id)?.close()
    }
  }

  func closeAll() {
    queue.async {
      self.sockets.values.forEach { $0.close() }
      self.sockets.removeAll()
    }
  }
}

final class UdpSocket {
  private let fd: Int32
  private let source: DispatchSourceRead
  private(set) var localPort: UInt16 = 0

  init(
    port: UInt16,
    broadcast: Bool,
    reuseAddress: Bool,
    multicastGroup: String?,
    queue: DispatchQueue,
    onMessage: @escaping (Data, String, UInt16) -> Void
  ) throws {
    let fd = Darwin.socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
    guard fd >= 0 else { throw DeviceLinkError("socket() failed: \(UdpSocket.lastError())") }

    var yes: Int32 = 1
    let size = socklen_t(MemoryLayout<Int32>.size)
    if reuseAddress {
      setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, size)
      setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &yes, size)
    }
    if broadcast {
      setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &yes, size)
    }

    var addr = sockaddr_in()
    addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
    addr.sin_family = sa_family_t(AF_INET)
    addr.sin_port = port.bigEndian
    addr.sin_addr = in_addr(s_addr: in_addr_t(0)) // INADDR_ANY
    let bound = withUnsafePointer(to: &addr) {
      $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
        Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
      }
    }
    guard bound == 0 else {
      let message = UdpSocket.lastError()
      Darwin.close(fd)
      throw DeviceLinkError("bind() failed: \(message)")
    }

    if let group = multicastGroup {
      var mreq = ip_mreq(imr_multiaddr: in_addr(s_addr: inet_addr(group)), imr_interface: in_addr(s_addr: in_addr_t(0)))
      guard setsockopt(fd, IPPROTO_IP, IP_ADD_MEMBERSHIP, &mreq, socklen_t(MemoryLayout<ip_mreq>.size)) == 0 else {
        let message = UdpSocket.lastError()
        Darwin.close(fd)
        throw DeviceLinkError("Joining \(group) failed: \(message). Is the multicast entitlement set?")
      }
    }

    _ = fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK)

    var local = sockaddr_in()
    var localLength = socklen_t(MemoryLayout<sockaddr_in>.size)
    _ = withUnsafeMutablePointer(to: &local) {
      $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(fd, $0, &localLength) }
    }

    self.fd = fd
    self.localPort = UInt16(bigEndian: local.sin_port)
    self.source = DispatchSource.makeReadSource(fileDescriptor: fd, queue: queue)
    source.setEventHandler {
      var buffer = [UInt8](repeating: 0, count: 65_535)
      while true {
        var from = sockaddr_storage()
        var fromLength = socklen_t(MemoryLayout<sockaddr_storage>.size)
        let count = buffer.withUnsafeMutableBytes { buf in
          withUnsafeMutablePointer(to: &from) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
              recvfrom(fd, buf.baseAddress, buf.count, 0, $0, &fromLength)
            }
          }
        }
        if count <= 0 { break }
        let (host, port) = UdpSocket.describe(&from, fromLength)
        onMessage(Data(buffer[0..<count]), host, port)
      }
    }
    source.setCancelHandler {
      Darwin.close(fd)
    }
    source.resume()
  }

  func send(_ data: Data, to host: String, port: UInt16) throws {
    var addr = sockaddr_in()
    addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
    addr.sin_family = sa_family_t(AF_INET)
    addr.sin_port = port.bigEndian
    if inet_pton(AF_INET, host, &addr.sin_addr) != 1 {
      // Not an IPv4 literal: resolve the name.
      var hints = addrinfo()
      hints.ai_family = AF_INET
      hints.ai_socktype = SOCK_DGRAM
      var result: UnsafeMutablePointer<addrinfo>?
      guard getaddrinfo(host, nil, &hints, &result) == 0, let info = result, let sa = info.pointee.ai_addr else {
        throw DeviceLinkError("Cannot resolve \(host)")
      }
      defer { freeaddrinfo(result) }
      addr.sin_addr = sa.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr }
    }
    let sent = data.withUnsafeBytes { buf in
      withUnsafePointer(to: &addr) {
        $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
          sendto(fd, buf.baseAddress, buf.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
        }
      }
    }
    if sent < 0 { throw DeviceLinkError("sendto() failed: \(UdpSocket.lastError())") }
  }

  func close() {
    source.cancel()
  }

  private static func describe(_ storage: inout sockaddr_storage, _ length: socklen_t) -> (String, UInt16) {
    var hostBuffer = [CChar](repeating: 0, count: Int(NI_MAXHOST))
    var portBuffer = [CChar](repeating: 0, count: Int(NI_MAXSERV))
    _ = withUnsafePointer(to: &storage) {
      $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
        getnameinfo($0, length, &hostBuffer, socklen_t(hostBuffer.count), &portBuffer, socklen_t(portBuffer.count), NI_NUMERICHOST | NI_NUMERICSERV)
      }
    }
    return (String(cString: hostBuffer), UInt16(String(cString: portBuffer)) ?? 0)
  }

  private static func lastError() -> String {
    String(cString: strerror(errno))
  }
}
