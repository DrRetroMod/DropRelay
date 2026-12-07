import AppKit
import CoreImage.CIFilterBuiltins
import SwiftUI

/// The pairing code, in its own window so it can be held up to a phone.
enum PairWindow {
    private static var window: NSWindow?

    static func show(_ relay: Relay) {
        if window == nil {
            let host = NSHostingController(rootView: PairView().environmentObject(relay))
            let window = NSWindow(contentViewController: host)
            window.title = "Pair a device"
            window.styleMask = [.titled, .closable, .fullSizeContentView]
            window.titlebarAppearsTransparent = true
            window.titleVisibility = .hidden
            window.isMovableByWindowBackground = true
            window.backgroundColor = NSColor(Theme.ground)
            window.isReleasedWhenClosed = false
            window.center()
            self.window = window
        }
        NSApp.activate(ignoringOtherApps: true)
        window?.makeKeyAndOrderFront(nil)
    }

    static func close() { window?.orderOut(nil) }
}

struct PairView: View {
    @EnvironmentObject var relay: Relay
    @State private var copied = false
    @ObservedObject private var look = Look.shared

    var body: some View {
        Group {
            if let device = relay.justPaired { PairedView(device: device) }
            else if let request = relay.request { RequestView(request: request) } else { codeView }
        }
        .padding(24)
        .frame(width: 360)
        .background(Theme.ground)
        .foregroundStyle(Theme.ink)
        .preferredColorScheme(.dark)
        .id(look.palette)
        .onChange(of: look.palette) { NSApp.windows.first { $0.title == "Pair a device" }?.backgroundColor = NSColor(Theme.ground) }
        .animation(.easeOut(duration: 0.2), value: relay.request?.id)
        .animation(.easeOut(duration: 0.2), value: relay.justPaired)
    }

    private var codeView: some View {
        let link = relay.pairingLink
        return VStack(spacing: 18) {
            HStack(spacing: 10) {
                Logo(size: 30)
                Text("Pair a device").font(.system(size: 22, weight: .bold))
            }
            .padding(.top, 8)

            // The easy way first: no camera needed, which suits handhelds like the Thor.
            VStack(alignment: .leading, spacing: 8) {
                Text("EASIEST: PAIR FROM ANDROID").font(.system(size: 11, weight: .bold)).foregroundStyle(Theme.muted)
                Text("No camera needed. The app finds this Mac on your Wi-Fi by itself.")
                    .font(.system(size: 12)).foregroundStyle(Theme.muted).fixedSize(horizontal: false, vertical: true)
                Step(n: 1, text: "Open DropRelay on your Android device, on the same Wi-Fi as this Mac.")
                Step(n: 2, text: "Tap \(relay.name) in the list of Macs.")
                Step(n: 3, text: "Check that both screens show the same 6-digit code, then click Pair here.")
                Text("\(relay.name) not in the list? Tap Enter its address and type \(relay.addresses.first ?? "the address below").")
                    .font(.system(size: 11)).foregroundStyle(Theme.muted).fixedSize(horizontal: false, vertical: true)
            }
            .padding(14)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 14).fill(Theme.panel))

            HStack(spacing: 8) {
                Rectangle().fill(Theme.raised).frame(height: 1)
                Text("or, with a camera, scan this code").font(.system(size: 11)).foregroundStyle(Theme.muted).fixedSize()
                Rectangle().fill(Theme.raised).frame(height: 1)
            }

            Image(nsImage: qrCode(link))
                .interpolation(.none)
                .resizable()
                .frame(width: 190, height: 190)
                .padding(12)
                .background(RoundedRectangle(cornerRadius: 16).fill(.white))
                .overlay(alignment: .center) { Logo(size: 36).padding(5).background(RoundedRectangle(cornerRadius: 8).fill(Theme.ground)) }

            Text("This code works once: the device that uses it gets a key of its own, and the code changes. Show it only to your own devices.")
                .font(.system(size: 11)).foregroundStyle(Theme.muted).multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)

            HStack {
                Text(relay.addresses.map { "\($0):\(relay.port)" }.joined(separator: "  ·  "))
                    .font(.system(size: 11, design: .monospaced)).foregroundStyle(Theme.muted).lineLimit(1)
                Spacer()
                PillButton(title: copied ? "Copied" : "Copy link") {
                    NSPasteboard.general.clearContents()
                    // Marked private, so DropRelay doesn't send its own key to devices already paired.
                    NSPasteboard.general.setString("", forType: .init("org.nspasteboard.ConcealedType"))
                    NSPasteboard.general.setString(link, forType: .string)
                    copied = true
                }
            }
        }
    }
}

/// Just paired: said for a moment before the window closes, rather than showing the QR code again.
private struct PairedView: View {
    let device: String

    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: "checkmark.circle.fill").font(.system(size: 46)).foregroundStyle(Theme.android)
            Text("Paired with \(device)").font(.system(size: 18, weight: .semibold)).lineLimit(2).multilineTextAlignment(.center)
            Text("Copies now go both ways.").font(.system(size: 13)).foregroundStyle(Theme.muted)
        }
        .padding(.vertical, 30)
        .frame(maxWidth: .infinity)
    }
}

/// Someone wants to pair by code. Accept only if the code here matches the one on the device.
private struct RequestView: View {
    @EnvironmentObject var relay: Relay
    let request: Relay.PairRequest

    var body: some View {
        VStack(spacing: 18) {
            HStack(spacing: 10) {
                Logo(size: 30)
                Text("Pair a device").font(.system(size: 22, weight: .bold))
            }
            .padding(.top, 8)
            VStack(spacing: 6) {
                Image(systemName: "smartphone").font(.system(size: 30)).foregroundStyle(Theme.android)
                Text(request.device).font(.system(size: 17, weight: .semibold)).lineLimit(1)
                Text("wants to share your clipboard").font(.system(size: 13)).foregroundStyle(Theme.muted)
            }
            Text(request.code)
                .font(.system(size: 44, weight: .bold, design: .rounded)).monospacedDigit()
                .padding(.vertical, 14).frame(maxWidth: .infinity)
                .background(RoundedRectangle(cornerRadius: 14).fill(Theme.panel))
            Text("Pair only if \(request.device) shows the same code. A different code means something else is answering.")
                .font(.system(size: 12)).foregroundStyle(Theme.muted).multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
            HStack(spacing: 10) {
                PillButton(title: "Decline") { relay.declinePairing() }
                PillButton(title: "Pair", primary: true) { relay.acceptPairing() }
                    .keyboardShortcut(.defaultAction)
            }
        }
    }
}

private struct Step: View {
    let n: Int
    let text: String

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            Text("\(n)").font(.system(size: 12, weight: .bold)).foregroundStyle(Theme.ground)
                .frame(width: 22, height: 22).background(Circle().fill(Theme.apple))
            Text(text).font(.system(size: 13)).fixedSize(horizontal: false, vertical: true)
        }
    }
}

/// High error correction, so the logo over the middle doesn't stop it scanning.
func qrCode(_ text: String) -> NSImage {
    let filter = CIFilter.qrCodeGenerator()
    filter.message = Data(text.utf8)
    filter.correctionLevel = "H"
    guard let output = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 8, y: 8)) else { return NSImage() }
    let rep = NSCIImageRep(ciImage: output)
    let image = NSImage(size: rep.size)
    image.addRepresentation(rep)
    return image
}
