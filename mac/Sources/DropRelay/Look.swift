import AppKit
import SwiftUI

/// The colour themes. Each sets the colours inside the app. The logo and the app's icon stay the same in all of them.
/// The same themes, with the same colours, are in the Android app.
enum Palette: String, CaseIterable, Identifiable {
    /// The first is the default.
    case sunset, ocean, grape, mint, mono

    var id: String { rawValue }
    var label: String { rawValue.prefix(1).uppercased() + rawValue.dropFirst() }

    /// ground, panel, raised, ink, muted, apple, android.
    private var hex: (UInt32, UInt32, UInt32, UInt32, UInt32, UInt32, UInt32) {
        switch self {
        case .sunset: (0x1A1315, 0x261C1F, 0x36282C, 0xF7EFEA, 0xB9A8A3, 0xFF8A65, 0xFFD166)
        case .ocean: (0x10161E, 0x18212C, 0x263342, 0xEEF4FA, 0xA0AFBF, 0x4DA3FF, 0x8BE0C8)
        case .grape: (0x15121C, 0x1F1A29, 0x2E2740, 0xF2EFF7, 0xADA6BD, 0xB39DFF, 0xFF8AC8)
        case .mint: (0x0F1917, 0x182522, 0x243532, 0xEEF5F2, 0xA0B5AF, 0x4FD1C5, 0xC6F36B)
        case .mono: (0x111111, 0x1C1C1C, 0x2B2B2B, 0xF2F2F2, 0xA6A6A6, 0xF2F2F2, 0x8C8C8C)
        }
    }

    var ground: UInt32 { hex.0 }
    var panel: UInt32 { hex.1 }
    var raised: UInt32 { hex.2 }
    var ink: UInt32 { hex.3 }
    var muted: UInt32 { hex.4 }
    /// Apple devices, and the main buttons.
    var apple: UInt32 { hex.5 }
    /// Android devices.
    var android: UInt32 { hex.6 }
    /// The front clip of the small logo that stands for this theme in the picker. Mono's is grey, to tell it from the rest.
    var clip: UInt32 { self == .mono ? android : apple }
}

/// The chosen theme. Main thread only.
final class Look: ObservableObject {
    static let shared = Look()

    @Published var palette: Palette {
        didSet {
            guard palette != oldValue else { return }
            UserDefaults.standard.set(palette.rawValue, forKey: "theme")
        }
    }

    private init() {
        palette = Palette(rawValue: UserDefaults.standard.string(forKey: "theme") ?? "") ?? .sunset
    }
}

extension NSColor {
    convenience init(hex: UInt32) {
        self.init(srgbRed: CGFloat(hex >> 16 & 0xFF) / 255, green: CGFloat(hex >> 8 & 0xFF) / 255, blue: CGFloat(hex & 0xFF) / 255, alpha: 1)
    }
}

enum AppIcon {
    /// Earlier versions gave the app a custom icon for each theme. It has one icon now, the one it's built with.
    static func restore() {
        let bundle = Bundle.main.bundlePath
        guard bundle.hasSuffix(".app"), FileManager.default.fileExists(atPath: bundle + "/Icon\r") else { return }
        NSWorkspace.shared.setIcon(nil, forFile: bundle, options: [])
        // Left behind empty otherwise.
        try? FileManager.default.removeItem(atPath: bundle + "/Icon\r")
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
