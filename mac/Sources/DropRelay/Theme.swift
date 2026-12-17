import AppKit
import SwiftUI

/// The chosen theme's colours (see Look). Views that use them are rebuilt when the theme changes.
enum Theme {
    private static var p: Palette { Look.shared.palette }
    static var ground: Color { Color(hex: p.ground) }
    static var panel: Color { Color(hex: p.panel) }
    static var raised: Color { Color(hex: p.raised) }
    static var ink: Color { Color(hex: p.ink) }
    static var muted: Color { Color(hex: p.muted) }
    static let caution = Color(hex: 0xFFD166)
    /// Apple devices, and the main buttons.
    static var apple: Color { Color(hex: p.apple) }
    /// Android devices.
    static var android: Color { Color(hex: p.android) }
}

extension Color {
    init(hex: UInt32) {
        self.init(.sRGB, red: Double(hex >> 16 & 0xFF) / 255, green: Double(hex >> 8 & 0xFF) / 255, blue: Double(hex & 0xFF) / 255)
    }
}

/// The DropRelay mark on a 72 grid: CoverRelay's C, with two clips sliding out of it, one for each side.
enum Mark {
    static let c = [CGPoint(x: 0, y: 0), CGPoint(x: 52, y: 0), CGPoint(x: 52, y: 13), CGPoint(x: 13, y: 13),
                    CGPoint(x: 13, y: 59), CGPoint(x: 52, y: 59), CGPoint(x: 52, y: 72), CGPoint(x: 0, y: 72)]
    /// The back clip (Android) and the front clip (Apple).
    static let back = CGRect(x: 38, y: 17, width: 34, height: 26)
    static let front = CGRect(x: 26, y: 31, width: 38, height: 28)
    /// The tab across the top of a clipboard, cut out of the front clip.
    static let tab = CGRect(x: 37, y: 27, width: 16, height: 8)
}

struct Logo: View {
    var size: CGFloat = 28
    /// It goes on this theme's ground. The app's own logo keeps Sunset's colours in every theme: only the theme picker passes another.
    var palette: Palette = .sunset

    var body: some View {
        Canvas { context, canvas in
            let p = palette
            let ground = Color(hex: p.ground)
            let s = canvas.width / 72
            func scaled(_ r: CGRect) -> CGRect { CGRect(x: r.minX * s, y: r.minY * s, width: r.width * s, height: r.height * s) }
            var c = Path()
            c.addLines(Mark.c.map { CGPoint(x: $0.x * s, y: $0.y * s) })
            c.closeSubpath()
            context.fill(c, with: .color(Color(hex: p.ink)))
            context.fill(Path(roundedRect: scaled(Mark.back), cornerRadius: 3 * s), with: .color(Color(hex: p.ink)))
            context.fill(Path(roundedRect: scaled(Mark.front).insetBy(dx: -2.5 * s, dy: -2.5 * s), cornerRadius: 5 * s), with: .color(ground))
            context.fill(Path(roundedRect: scaled(Mark.front), cornerRadius: 3 * s), with: .color(Color(hex: p.clip)))
            context.fill(Path(roundedRect: scaled(Mark.tab), cornerRadius: 2 * s), with: .color(ground))
        }
        .frame(width: size, height: size)
    }
}

/// The mark on its tile, as in the app's icon, in the same colours in every theme. The thin edge shows the tile on a dark background.
struct IconTile: View {
    var size: CGFloat

    var body: some View {
        let tile = RoundedRectangle(cornerRadius: size * 0.219)
        Logo(size: size * 0.643)
            .frame(width: size, height: size)
            .background(tile.fill(Color(hex: Palette.sunset.ground)))
            .overlay(tile.strokeBorder(Theme.raised, lineWidth: 1))
    }
}

/// The app's icon with a title beside it. CoverRelay, SaveSwap, DropRelay and FolderTree all use these proportions, so
/// change them together: the gap is 0.18 of the icon, and the title is 0.605 of it, in the system's bold.
struct IconTitle: View {
    var text = "DropRelay"
    var icon: CGFloat = 28

    var body: some View {
        HStack(spacing: icon * 0.18) {
            IconTile(size: icon)
            Text(text).font(.system(size: icon * 0.605, weight: .bold)).tracking(icon * 0.605 * -0.02)
        }
    }
}

/// The menu bar icon: a template image, so macOS colours it for light and dark menu bars.
enum MenuIcon {
    static func image(connected: Bool) -> NSImage {
        let image = NSImage(size: NSSize(width: 18, height: 18), flipped: true) { rect in
            let s = rect.width / 72
            NSColor.black.setFill()
            let c = NSBezierPath()
            c.move(to: NSPoint(x: Mark.c[0].x * s, y: Mark.c[0].y * s))
            Mark.c.dropFirst().forEach { c.line(to: NSPoint(x: $0.x * s, y: $0.y * s)) }
            c.close()
            c.fill()
            let front = NSRect(x: Mark.front.minX * s, y: Mark.front.minY * s, width: Mark.front.width * s, height: Mark.front.height * s)
            if connected {
                NSBezierPath(roundedRect: front, xRadius: 2, yRadius: 2).fill()
            } else {
                // Hollow until a device is connected.
                let outline = NSBezierPath(roundedRect: front.insetBy(dx: 0.7, dy: 0.7), xRadius: 1.5, yRadius: 1.5)
                outline.lineWidth = 1.4
                NSColor.black.setStroke()
                outline.stroke()
            }
            return true
        }
        image.isTemplate = true
        return image
    }
}

/// A rounded, clickable row background that lights up under the pointer.
struct Hover: ViewModifier {
    @State private var over = false
    var base: Color = Theme.panel

    func body(content: Content) -> some View {
        content
            .background(RoundedRectangle(cornerRadius: 10).fill(over ? Theme.raised : base))
            .contentShape(RoundedRectangle(cornerRadius: 10))
            .onHover { over = $0 }
    }
}

extension View {
    func hoverRow(base: Color = Theme.panel) -> some View { modifier(Hover(base: base)) }
}

struct PillButton: View {
    let title: String
    var primary = false
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(primary ? Theme.ground : Theme.ink)
                .padding(.horizontal, 14)
                .frame(height: 30)
                .background(RoundedRectangle(cornerRadius: 8).fill(primary ? Theme.apple : Theme.raised))
        }
        .buttonStyle(.plain)
    }
}
