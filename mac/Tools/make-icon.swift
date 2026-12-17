// Draws the DropRelay app icon into an .iconset folder: swift make-icon.swift <out.iconset> [android-res-dir]
import AppKit

let out = URL(fileURLWithPath: CommandLine.arguments[1])
try? FileManager.default.createDirectory(at: out, withIntermediateDirectories: true)

func color(_ hex: UInt32) -> NSColor {
    NSColor(srgbRed: CGFloat(hex >> 16 & 0xFF) / 255, green: CGFloat(hex >> 8 & 0xFF) / 255, blue: CGFloat(hex & 0xFF) / 255, alpha: 1)
}

// The Relay theme's colours (Look.swift): the same black, white and orange as SaveSwap.
let ground = color(0x1B1A1F), groundTop = ground, ink = color(0xFFFFFF), apple = color(0xFF8A1F), android = color(0xFFFFFF)

func draw(_ px: Int) -> Data {
    let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: px, pixelsHigh: px, bitsPerSample: 8, samplesPerPixel: 4,
                               hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
    let size = CGFloat(px)
    // macOS icon grid: an 824 squircle-ish rounded square inside 1024.
    let inset = size * 100 / 1024
    let tile = NSRect(x: inset, y: inset, width: size - inset * 2, height: size - inset * 2)
    let shape = NSBezierPath(roundedRect: tile, xRadius: tile.width * 0.225, yRadius: tile.width * 0.225)
    NSGradient(starting: groundTop, ending: ground)!.draw(in: shape, angle: -90)

    // The mark on its 72 grid, flipped so y runs down like the SVG.
    let s = tile.width * 0.62 / 72
    let ox = tile.midX - 36 * s + 2 * s, oy = tile.midY + 36 * s
    func p(_ x: CGFloat, _ y: CGFloat) -> NSPoint { NSPoint(x: ox + x * s, y: oy - y * s) }
    func r(_ x: CGFloat, _ y: CGFloat, _ w: CGFloat, _ h: CGFloat) -> NSRect { NSRect(x: ox + x * s, y: oy - (y + h) * s, width: w * s, height: h * s) }

    let c = NSBezierPath()
    c.move(to: p(0, 0)); [p(52, 0), p(52, 13), p(13, 13), p(13, 59), p(52, 59), p(52, 72), p(0, 72)].forEach { c.line(to: $0) }
    c.close()
    ink.setFill(); c.fill()
    android.setFill(); NSBezierPath(roundedRect: r(38, 17, 34, 26), xRadius: 3 * s, yRadius: 3 * s).fill()
    ground.setFill(); NSBezierPath(roundedRect: r(23.5, 28.5, 43, 33), xRadius: 5 * s, yRadius: 5 * s).fill()
    apple.setFill(); NSBezierPath(roundedRect: r(26, 31, 38, 28), xRadius: 3 * s, yRadius: 3 * s).fill()
    ground.setFill(); NSBezierPath(roundedRect: r(37, 27, 16, 8), xRadius: 2 * s, yRadius: 2 * s).fill()

    NSGraphicsContext.restoreGraphicsState()
    return rep.representation(using: .png, properties: [:])!
}

for (points, scales) in [(16, [1, 2]), (32, [1, 2]), (128, [1, 2]), (256, [1, 2]), (512, [1, 2])] {
    for scale in scales {
        let name = scale == 1 ? "icon_\(points)x\(points).png" : "icon_\(points)x\(points)@2x.png"
        try! draw(points * scale).write(to: out.appendingPathComponent(name))
    }
}
// Also a large one, for the README.
try! draw(1024).write(to: out.deletingLastPathComponent().appendingPathComponent("icon-1024.png"))
