import ExpoModulesCore
import Foundation
import NetworkExtension

/// Joins a device's own access point. Needs the com.apple.developer.networking.HotspotConfiguration
/// entitlement (config plugin option `hotspot: true`). iOS asks the user to confirm.
final class WifiController {
  private var joinedSsid: String?

  func join(ssid: String, password: String?, promise: Promise) {
    let configuration: NEHotspotConfiguration
    if let password, !password.isEmpty {
      configuration = NEHotspotConfiguration(ssid: ssid, passphrase: password, isWEP: false)
    } else {
      configuration = NEHotspotConfiguration(ssid: ssid)
    }
    configuration.joinOnce = true

    NEHotspotConfigurationManager.shared.apply(configuration) { [weak self] error in
      if let error = error as NSError?,
         !(error.domain == NEHotspotConfigurationErrorDomain
           && error.code == NEHotspotConfigurationError.alreadyAssociated.rawValue) {
        promise.reject("ERR_WIFI_JOIN", error.localizedDescription)
        return
      }
      // Note: iOS can report success even if the join silently failed (e.g. wrong password).
      // Confirm by connecting to the device afterwards.
      self?.joinedSsid = ssid
      promise.resolve()
    }
  }

  func release() {
    if let ssid = joinedSsid {
      NEHotspotConfigurationManager.shared.removeConfiguration(forSSID: ssid)
    }
    joinedSsid = nil
  }
}
