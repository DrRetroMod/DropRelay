import SwiftUI

/// What opens from the menu bar.
struct Panel: View {
    @EnvironmentObject var relay: Relay
    @State private var confirmReset = false
    @State private var unpairing: Relay.Device?
    @State private var rowHeights: [Int: CGFloat] = [:]
    @State private var dropping = false

    /// The first three rows, and the gaps between them.
    private var visibleHeight: CGFloat {
        let shown = min(relay.history.count, 3)
        let rows = (0..<shown).reduce(CGFloat(0)) { $0 + (rowHeights[$1] ?? 58) }
        return rows + CGFloat(max(shown - 1, 0)) * 4
    }
    @ObservedObject private var look = Look.shared
    @ObservedObject private var updater = Updater.shared

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            header
            if let problem = relay.problem { Warning(text: problem) }
            if let note = relay.bluetoothNote { Warning(text: note) }
            UpdateNote(updater: updater)
            devices
            files
            recent
            VStack(alignment: .leading, spacing: 6) {
                Text("THEME").font(.system(size: 11, weight: .bold)).foregroundStyle(Theme.muted)
                ThemePicker()
            }
            footer
        }
        .id(look.palette)
        .padding(14)
        .frame(width: 360)
        .background(Theme.ground)
        .foregroundStyle(Theme.ink)
        .preferredColorScheme(.dark)
        .alert("Reset pairing?", isPresented: $confirmReset) {
            Button("Reset", role: .destructive) { relay.resetPairing(); PairWindow.show(relay) }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Every paired device is disconnected, and has to pair again.")
        }
        .alert("Unpair \(unpairing?.name ?? "this device")?", isPresented: Binding(get: { unpairing != nil }, set: { if !$0 { unpairing = nil } })) {
            Button("Unpair", role: .destructive) { if let device = unpairing { relay.unpair(device.id) }; unpairing = nil }
            Button("Cancel", role: .cancel) { unpairing = nil }
        } message: {
            Text("It stops sharing the clipboard straight away, and would have to pair again. Your other devices aren't affected.")
        }
    }

    private var header: some View {
        HStack(spacing: 10) {
            Logo(size: 26)
            Text("DropRelay").font(.system(size: 17, weight: .bold))
            Spacer()
            Button { relay.paused.toggle() } label: {
                HStack(spacing: 6) {
                    Circle().fill(relay.paused ? Theme.caution : Theme.android).frame(width: 7, height: 7)
                    Text(relay.paused ? "Paused" : "Syncing").font(.system(size: 12, weight: .semibold))
                }
                .padding(.horizontal, 10).frame(height: 26)
                .background(Capsule().fill(Theme.raised))
            }
            .buttonStyle(.plain)
            .help(relay.paused ? "Resume syncing" : "Pause syncing in both directions")
        }
    }

    private var devices: some View {
        VStack(alignment: .leading, spacing: 6) {
            if relay.devices.isEmpty {
                HStack(spacing: 10) {
                    Image(systemName: "antenna.radiowaves.left.and.right").foregroundStyle(Theme.muted)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("No devices paired").font(.system(size: 13, weight: .semibold))
                        Text(relay.listening ? "Waiting on \(relay.name)" : "Starting…").font(.system(size: 11)).foregroundStyle(Theme.muted)
                    }
                    Spacer()
                    PillButton(title: "Pair", primary: true) { PairWindow.show(relay) }
                }
                .padding(10)
                .background(RoundedRectangle(cornerRadius: 10).fill(Theme.panel))
            } else {
                ForEach(relay.devices) { device in
                    HStack(spacing: 10) {
                        Image(systemName: "smartphone").foregroundStyle(device.connected ? Theme.android : Theme.muted)
                        Text(device.name).font(.system(size: 13, weight: .semibold)).lineLimit(1)
                        Spacer()
                        Circle().fill(device.connected ? Theme.android : Theme.raised).frame(width: 7, height: 7)
                        if device.auto { Text("Auto").font(.system(size: 11, weight: .bold)).foregroundStyle(Theme.android) }
                        Text(device.connected ? (device.overBluetooth ? "Connected over Bluetooth" : "Connected") : "Not connected").font(.system(size: 11)).foregroundStyle(Theme.muted)
                    }
                    .padding(10)
                    .hoverRow()
                    .contextMenu {
                        Button(device.auto ? "Stop auto-accepting from \(device.name)" : "Auto-accept sends from \(device.name)") { relay.setAutoAccept(device.id, !device.auto) }
                        Button("Save its files in…") { relay.chooseSaveFolder(device.id) }
                        Divider()
                        Button("Unpair \(device.name)…", role: .destructive) { unpairing = device }
                    }
                    .help("Right-click for auto-accept, its save folder, or to unpair")
                }
            }
        }
    }

    /// Files: what's waiting to be pasted here, the Send button, and a place to drop files.
    private var files: some View {
        VStack(alignment: .leading, spacing: 6) {
            if let shelf = relay.shelf {
                HStack(alignment: .top, spacing: 10) {
                    Image(systemName: "doc.on.clipboard.fill").foregroundStyle(Theme.android)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Ready to paste: \(describe(shelf.items))").font(.system(size: 13, weight: .semibold)).lineLimit(2)
                        Text("From \(shelf.from). Paste it in Finder or any app.").font(.system(size: 11)).foregroundStyle(Theme.muted)
                    }
                    Spacer()
                }
                .padding(10)
                .background(RoundedRectangle(cornerRadius: 10).fill(Theme.panel))
            }
            if let activity = relay.activity {
                Text(activity).font(.system(size: 12)).foregroundStyle(Theme.muted)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            HStack(spacing: 10) {
                Image(systemName: "square.and.arrow.up").foregroundStyle(dropping ? Theme.android : Theme.muted)
                Text(dropping ? "Drop to send" : "Copy files, then paste on the other device. Or drop them here.")
                    .font(.system(size: 11)).foregroundStyle(Theme.muted)
                Spacer()
                PillButton(title: "Send…") { chooseFiles() }
            }
            .padding(10)
            .background(RoundedRectangle(cornerRadius: 10).fill(dropping ? Theme.raised : Theme.panel))
            .onDrop(of: [.fileURL], isTargeted: $dropping) { providers in
                var urls: [URL] = []
                let group = DispatchGroup()
                for provider in providers {
                    group.enter()
                    _ = provider.loadObject(ofClass: URL.self) { url, _ in
                        if let url { DispatchQueue.main.async { urls.append(url) } }
                        group.leave()
                    }
                }
                group.notify(queue: .main) { if !urls.isEmpty { relay.sendFiles(urls) } }
                return true
            }
        }
    }

    private func chooseFiles() {
        let panel = NSOpenPanel()
        panel.allowsMultipleSelection = true
        panel.canChooseDirectories = true
        panel.canChooseFiles = true
        panel.message = "Choose files or folders to send"
        NSApp.activate(ignoringOtherApps: true)
        if panel.runModal() == .OK { relay.sendFiles(panel.urls) }
    }

    private var recent: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text("RECENT").font(.system(size: 11, weight: .bold)).foregroundStyle(Theme.muted)
                if relay.history.count > 3 {
                    HStack(spacing: 3) {
                        Image(systemName: "chevron.down")
                        Text("scroll for \(relay.history.count - 3) more")
                    }
                    .font(.system(size: 11)).foregroundStyle(Theme.muted.opacity(0.8))
                }
                Spacer()
                if !relay.history.isEmpty {
                    Button("Clear") { relay.clearHistory() }.buttonStyle(.plain).font(.system(size: 11)).foregroundStyle(Theme.muted)
                }
            }
            if relay.history.isEmpty {
                Text("Copy text on this Mac, your iPhone or iPad, or an Android device. It shows up here and on every clipboard.")
                    .font(.system(size: 12)).foregroundStyle(Theme.muted)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(12)
                    .background(RoundedRectangle(cornerRadius: 10).fill(Theme.panel))
            } else {
                // Three clips at most, then it scrolls.
                ScrollView {
                    VStack(spacing: 4) {
                        ForEach(Array(relay.history.enumerated()), id: \.element.id) { index, clip in
                            ClipRow(clip: clip) { relay.use(clip) }
                                .background(GeometryReader { Color.clear.preference(key: RowHeights.self, value: [index: $0.size.height]) })
                        }
                    }
                }
                .scrollIndicators(.visible)
                .frame(height: visibleHeight)
                .onPreferenceChange(RowHeights.self) { rowHeights = $0 }
            }
        }
    }

    private var footer: some View {
        HStack {
            PillButton(title: "Pair a device") { PairWindow.show(relay) }
            Spacer()
            Menu {
                Toggle("Open at login", isOn: $relay.openAtLogin)
                Toggle("Use Bluetooth too", isOn: $relay.useBluetooth)
                Picker("Theme", selection: $look.palette) {
                    ForEach(Palette.allCases) { Text($0.label).tag($0) }
                }
                Divider()
                Toggle("Update automatically", isOn: $updater.automatic)
                Toggle("Include betas", isOn: $updater.includeBetas)
                Button("Check for updates") { updater.check() }
                Divider()
                Button("Reset pairing…") { confirmReset = true }
                Divider()
                Button("Quit DropRelay") { NSApp.terminate(nil) }
            } label: {
                Image(systemName: "gearshape.fill").foregroundStyle(Theme.muted)
            }
            .menuStyle(.borderlessButton)
            .menuIndicator(.hidden)
            .fixedSize()
        }
    }
}

private struct RowHeights: PreferenceKey {
    static var defaultValue: [Int: CGFloat] = [:]
    static func reduce(value: inout [Int: CGFloat], nextValue: () -> [Int: CGFloat]) { value.merge(nextValue()) { $1 } }
}

struct ClipRow: View {
    let clip: Clip
    let action: () -> Void
    @State private var copied = false

    var body: some View {
        Button {
            action()
            copied = true
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { copied = false }
        } label: {
            HStack(alignment: .top, spacing: 10) {
                RoundedRectangle(cornerRadius: 2).fill(clip.fromApple ? Theme.apple : Theme.android).frame(width: 3)
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 4) {
                        Image(systemName: icon).font(.system(size: 10))
                        Text(clip.device).lineLimit(1)
                        Text("·")
                        TimelineView(.periodic(from: .now, by: 30)) { _ in Text(ago(clip.at)) }
                        Spacer()
                        if copied { Text("On every clipboard").foregroundStyle(Theme.android) }
                    }
                    .font(.system(size: 11)).foregroundStyle(Theme.muted)
                    Text(clip.text.trimmingCharacters(in: .whitespacesAndNewlines))
                        .font(.system(size: 13)).lineLimit(2).multilineTextAlignment(.leading)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
            .padding(10)
            .hoverRow()
        }
        .buttonStyle(.plain)
        .help("Copy to every device")
    }

    private var icon: String {
        if !clip.fromApple { return "smartphone" }
        return clip.device == "iPhone or iPad" ? "iphone" : "laptopcomputer"
    }
}

/// Shows only while an update is on its way, waiting, just checked, or failed.
struct UpdateNote: View {
    @ObservedObject var updater: Updater

    var body: some View {
        switch updater.phase {
        case .idle:
            EmptyView()
        case .checking:
            note("Checking for updates…")
        case .upToDate:
            note("DropRelay \(updater.current) is the latest version.")
        case .downloading(let version):
            note("Downloading DropRelay \(version)…")
        case .ready(let version):
            HStack {
                Text("DropRelay \(version) is ready.").font(.system(size: 12))
                Spacer()
                PillButton(title: "Restart to update", primary: true) { updater.install() }
            }
            .padding(10)
            .background(RoundedRectangle(cornerRadius: 10).fill(Theme.panel))
        case .failed(let text):
            Warning(text: text)
        }
    }

    private func note(_ text: String) -> some View {
        Text(text).font(.system(size: 12)).foregroundStyle(Theme.muted)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(10)
            .background(RoundedRectangle(cornerRadius: 10).fill(Theme.panel))
    }
}

struct Warning: View {
    let text: String

    var body: some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(Theme.caution)
            Text(text).font(.system(size: 12)).foregroundStyle(Theme.caution)
        }
        .padding(10)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 10).fill(Theme.caution.opacity(0.12)))
    }
}

func ago(_ date: Date) -> String {
    let seconds = Int(Date().timeIntervalSince(date))
    if seconds < 60 { return "just now" }
    if seconds < 3600 { return "\(seconds / 60) min ago" }
    if seconds < 86400 { return "\(seconds / 3600) h ago" }
    return date.formatted(date: .abbreviated, time: .omitted)
}
