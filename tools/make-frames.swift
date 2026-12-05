// Renders numbered 640x360 JPEG test frames for the mock camera (no external tools needed).
// Usage: swift make-frames.swift <outDir> [count]
import AppKit

let out = CommandLine.arguments[1]
let count = CommandLine.arguments.count > 2 ? Int(CommandLine.arguments[2])! : 30
let size = NSSize(width: 640, height: 360)

for i in 0..<count {
  let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: 640, pixelsHigh: 360, bitsPerSample: 8,
                             samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB,
                             bytesPerRow: 0, bitsPerPixel: 0)!
  NSGraphicsContext.saveGraphicsState()
  NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
  let hue = CGFloat(i) / CGFloat(count)
  NSColor(calibratedHue: hue, saturation: 0.6, brightness: 0.5, alpha: 1).setFill()
  NSRect(origin: .zero, size: size).fill()
  NSColor.white.setFill()
  NSRect(x: CGFloat(i) * (640 - 40) / CGFloat(max(count - 1, 1)), y: 20, width: 40, height: 40).fill()
  let text = "DEVICE LINK MOCK  #\(i)" as NSString
  text.draw(at: NSPoint(x: 40, y: 160), withAttributes: [
    .font: NSFont.boldSystemFont(ofSize: 36), .foregroundColor: NSColor.white,
  ])
  NSGraphicsContext.restoreGraphicsState()
  let jpeg = rep.representation(using: .jpeg, properties: [.compressionFactor: 0.7])!
  try! jpeg.write(to: URL(fileURLWithPath: "\(out)/frame\(String(format: "%02d", i)).jpg"))
}
print("wrote \(count) frames to \(out)")
