import AppKit
import SwiftUI

/// The colour themes. Each sets the panel's colours, the logo, and the app's icon. The same themes, with the same
/// colours, are in the Android app.
enum Palette: String, CaseIterable, Identifiable {
    case relay, sunset, grape, mint, mono

    var id: String { rawValue }
    var label: String { rawValue.prefix(1).uppercased() + rawValue.dropFirst() }

    /// ground, panel, raised, ink, muted, apple, android, and the lighter top of the icon's tile.
    private var hex: (UInt32, UInt32, UInt32, UInt32, UInt32, UInt32, UInt32, UInt32) {
        switch self {
        case .relay: (0x12171A, 0x1C2327, 0x2A3338, 0xF1F3EE, 0xA3AFB3, 0x5CC8E8, 0x9AD06B, 0x223038)
        case .sunset: (0x1A1315, 0x261C1F, 0x36282C, 0xF7EFEA, 0xB9A8A3, 0xFF8A65, 0xFFD166, 0x33242A)
        case .grape: (0x15121C, 0x1F1A29, 0x2E2740, 0xF2EFF7, 0xADA6BD, 0xB39DFF, 0xFF8AC8, 0x2A2238)
        case .mint: (0x0F1917, 0x182522, 0x243532, 0xEEF5F2, 0xA0B5AF, 0x4FD1C5, 0xC6F36B, 0x1C302C)
        case .mono: (0x111111, 0x1C1C1C, 0x2B2B2B, 0xF2F2F2, 0xA6A6A6, 0xF2F2F2, 0x8C8C8C, 0x262626)
        }
    }

    var ground: UInt32 { hex.0 }
    var panel: UInt32 { hex.1 }
    var raised: UInt32 { hex.2 }
    var ink: UInt32 { hex.3 }
    var muted: UInt32 { hex.4 }
    /// Apple devices, the front clip, and the main buttons.
    var apple: UInt32 { hex.5 }
    /// Android devices, and the back clip.
    var android: UInt32 { hex.6 }
    var tileTop: UInt32 { hex.7 }
}

/// The chosen theme. Main thread only.
final class Look: ObservableObject {
    static let shared = Look()

    @Published var palette: Palette {
        didSet {
            guard palette != oldValue else { return }
            UserDefaults.standard.set(palette.rawValue, forKey: "theme")
            AppIcon.apply(palette)
        }
    }

    private init() {
        palette = Palette(rawValue: UserDefaults.standard.string(forKey: "theme") ?? "") ?? .relay
        AppIcon.apply(palette)
    }
}

extension NSColor {
    convenience init(hex: UInt32) {
        self.init(srgbRed: CGFloat(hex >> 16 & 0xFF) / 255, green: CGFloat(hex >> 8 & 0xFF) / 255, blue: CGFloat(hex & 0xFF) / 255, alpha: 1)
    }
}

/// The app's icon in the chosen theme: shown in Finder, Launchpad, Login Items and the app's own dialogs.
enum AppIcon {
    static func apply(_ palette: Palette) {
        let image = draw(palette)
        NSApp?.applicationIconImage = image
        // The built-in icon is the Relay theme, so that one needs no custom icon. Finder may take a moment to
        // catch up. Fails quietly if the app sits somewhere it can't write to.
        let bundle = Bundle.main.bundlePath
        guard bundle.hasSuffix(".app") else { return }
        NSWorkspace.shared.setIcon(palette == .relay ? nil : image, forFile: bundle, options: [])
    }

    /// The same drawing as Tools/make-icon.swift.
    static func draw(_ p: Palette, size: CGFloat = 512) -> NSImage {
        NSImage(size: NSSize(width: size, height: size), flipped: false) { _ in
            let ground = NSColor(hex: p.ground)
            let inset = size * 100 / 1024
            let tile = NSRect(x: inset, y: inset, width: size - inset * 2, height: size - inset * 2)
            let shape = NSBezierPath(roundedRect: tile, xRadius: tile.width * 0.225, yRadius: tile.width * 0.225)
            NSGradient(starting: NSColor(hex: p.tileTop), ending: ground)!.draw(in: shape, angle: -90)

            let s = tile.width * 0.62 / 72
            let ox = tile.midX - 36 * s + 2 * s, oy = tile.midY + 36 * s
            func pt(_ x: CGFloat, _ y: CGFloat) -> NSPoint { NSPoint(x: ox + x * s, y: oy - y * s) }
            func r(_ x: CGFloat, _ y: CGFloat, _ w: CGFloat, _ h: CGFloat) -> NSRect { NSRect(x: ox + x * s, y: oy - (y + h) * s, width: w * s, height: h * s) }
            let c = NSBezierPath()
            c.move(to: pt(0, 0)); [pt(52, 0), pt(52, 13), pt(13, 13), pt(13, 59), pt(52, 59), pt(52, 72), pt(0, 72)].forEach { c.line(to: $0) }
            c.close()
            NSColor(hex: p.ink).setFill(); c.fill()
            NSColor(hex: p.android).setFill(); NSBezierPath(roundedRect: r(38, 17, 34, 26), xRadius: 3 * s, yRadius: 3 * s).fill()
            ground.setFill(); NSBezierPath(roundedRect: r(23.5, 28.5, 43, 33), xRadius: 5 * s, yRadius: 5 * s).fill()
            NSColor(hex: p.apple).setFill(); NSBezierPath(roundedRect: r(26, 31, 38, 28), xRadius: 3 * s, yRadius: 3 * s).fill()
            ground.setFill(); NSBezierPath(roundedRect: r(37, 27, 16, 8), xRadius: 2 * s, yRadius: 2 * s).fill()
            return true
        }
    }
}

/// A swatch for each theme, showing its logo on its own background.
struct ThemePicker: View {
    @ObservedObject var look = Look.shared

    var body: some View {
        HStack(spacing: 6) {
            ForEach(Palette.allCases) { p in
                let chosen = p == look.palette
                Button { look.palette = p } label: {
                    VStack(spacing: 3) {
                        Logo(size: 22, palette: p)
                        Text(p.label).font(.system(size: 10, weight: chosen ? .semibold : .regular))
                            .foregroundStyle(Color(hex: chosen ? p.ink : p.muted))
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 6)
                    .background(RoundedRectangle(cornerRadius: 8).fill(Color(hex: p.ground)))
                    .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(chosen ? Color(hex: p.apple) : Theme.raised, lineWidth: chosen ? 2 : 1))
                    .contentShape(RoundedRectangle(cornerRadius: 8))
                }
                .buttonStyle(.plain)
                .help("\(p.label) theme")
            }
        }
    }
}
