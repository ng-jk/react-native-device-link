import ExpoModulesCore
import UIKit

/// Placeholder. iOS has no built-in RTSP player (AVPlayer only plays HLS/MP4).
/// To implement: add MobileVLCKit (simplest) or FFmpeg + VideoToolbox decoding into an
/// AVSampleBufferDisplayLayer, and start playback when `url` changes.
final class RtspView: ExpoView {
  let onPlayerError = EventDispatcher()

  var url: String? {
    didSet {
      guard url != oldValue, url != nil else { return }
      onPlayerError(["message": "RTSP playback is not implemented on iOS yet"])
    }
  }

  var forceTcp = true

  private let label = UILabel()

  required init(appContext: AppContext? = nil) {
    super.init(appContext: appContext)
    clipsToBounds = true
    backgroundColor = .black
    label.text = "RTSP (iOS player not implemented)"
    label.textColor = .lightGray
    label.textAlignment = .center
    label.numberOfLines = 0
    addSubview(label)
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    label.frame = bounds.insetBy(dx: 8, dy: 8)
  }
}
