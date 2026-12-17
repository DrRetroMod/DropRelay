import AppKit
import SwiftUI

@main
struct DropRelayApp: App {
    @StateObject private var relay = Relay()

    init() {
        Updater.settleOtherCopies()
        AppIcon.restore()
        Updater.shared.start()
    }

    var body: some Scene {
        MenuBarExtra {
            Panel().environmentObject(relay)
        } label: {
            Image(nsImage: MenuIcon.image(connected: relay.anyConnected && !relay.paused))
        }
        .menuBarExtraStyle(.window)
    }
}
