import AppKit
import Combine
import CryptoKit
import ServiceManagement

/// Everything the menu bar shows, and the glue between the clipboard and connected devices. Main thread only.
final class Relay: ObservableObject {
    /// A paired device, whether connected right now or not.
    struct Device: Identifiable, Equatable {
        let id: UUID
        let name: String
        let connected: Bool
        var overBluetooth = false
        var auto = false
        var folder: String?
    }

    /// A device asking to pair by code. Both screens show `code`; the person accepts here if they match.
    struct PairRequest: Identifiable {
        let id = UUID()
        let device: String
        let code: String
        fileprivate let peer: Peer
        fileprivate let secret: Data
    }

    @Published private(set) var devices: [Device] = []
    var anyConnected: Bool { devices.contains(where: \.connected) }
    @Published private(set) var request: PairRequest?
    /** A device that just paired, by either way: the pairing window says so for a moment, then closes. */
    @Published private(set) var justPaired: String?

    private func paired(_ device: String) {
        justPaired = device
        PairWindow.show(self)
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) { [weak self] in
            guard self?.justPaired == device else { return }
            PairWindow.close()
            self?.justPaired = nil
        }
    }
    /// Kept in memory only, and lost when DropRelay quits.
    @Published private(set) var history: [Clip] = []
    @Published private(set) var listening = false
    @Published private(set) var problem: String?
    @Published var paused = UserDefaults.standard.bool(forKey: "paused") {
        didSet { UserDefaults.standard.set(paused, forKey: "paused") }
    }
    @Published var openAtLogin = SMAppService.mainApp.status == .enabled {
        didSet {
            guard openAtLogin != (SMAppService.mainApp.status == .enabled) else { return }
            do { openAtLogin ? try SMAppService.mainApp.register() : try SMAppService.mainApp.unregister() }
            catch { problem = "Couldn't change Open at login: \(error.localizedDescription)" }
        }
    }

    let port = defaultPort
    let name = Host.current().localizedName ?? "Mac"

    /// Files offered by another device and waiting on this Mac's clipboard to be pasted. One paste, then gone.
    @Published private(set) var shelf: RemoteBatch? {
        didSet { if oldValue !== shelf { oldValue?.discard() } }
    }
    /// A line about a file transfer that's happening or just ended.
    @Published private(set) var activity: String?
    private let transfers = Transfers()
    private lazy var dav = Dav(transfers: transfers)
    /// The last thing this Mac offered by copy, withdrawn when something else is copied.
    private var offered: String?
    private let keys = Keyring()
    private let watcher = PasteboardWatcher()
    private var server: Server?
    private var bluetooth: BluetoothServer?
    private var bluetoothProblem: String?
    private var peers: [UUID: Peer] = [:]
    /// Clip ids seen recently, so the same message is never applied twice.
    private var seen: [String] = []
    private var pinger: Timer?
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()

    init() {
        watcher.onCopy = { [weak self] text, remote in self?.copiedHere(text, remote: remote) }
        watcher.onFiles = { [weak self] urls in self?.copiedFiles(urls) }
        watcher.onImage = { [weak self] png in self?.copiedImage(png) }
        watcher.onForeign = { [weak self] in self?.shelf = nil }
        transfers.send = { [weak self] wire, id in DispatchQueue.main.async { self?.sendToConnection(wire, id) } }
        transfers.deviceName = { [weak self] id in self?.peers[id]?.name ?? "your device" }
        TransferCard.shared.onCancel = { [weak self] job in
            guard let self else { return }
            if job.incoming { transfers.cancelDownloads(job.id) } else { transfers.stopServing(job.id, why: "Cancelled on \(name)") }
        }
        watcher.start()
        // The paste-triggered receive (Dav.swift). Turn it off with: defaults write app.droprelay.mac davPaste -bool false
        // Without it, or if its mount can't be made, files are fetched when the offer is accepted.
        if UserDefaults.standard.object(forKey: "davPaste") as? Bool ?? true { DispatchQueue.global().async { [weak self] in self?.dav.start() } }
        NotificationCenter.default.addObserver(forName: NSApplication.willTerminateNotification, object: nil, queue: nil) { [weak self] _ in self?.dav.stop() }
        listen()
        if useBluetooth { startBluetooth() }
        // Routers drop idle connections, often after a few minutes. Every 30 seconds is enough, and costs little.
        let timer = Timer(timeInterval: 30, repeats: true) { [weak self] _ in self?.broadcast(Wire(t: "ping")) }
        timer.tolerance = 5
        RunLoop.main.add(timer, forMode: .common)
        pinger = timer
        refreshDevices()
        // The first time, say hello with the pairing code, since a menu bar app is otherwise easy to miss.
        if !UserDefaults.standard.bool(forKey: "welcomed") {
            UserDefaults.standard.set(true, forKey: "welcomed")
            DispatchQueue.main.async { PairWindow.show(self) }
        }
    }

    // MARK: Pairing

    /// What the QR code holds: the key, and where to find this Mac.
    var pairingLink: String {
        var parts = URLComponents()
        parts.scheme = "droprelay"
        parts.host = "pair"
        parts.queryItems = [
            URLQueryItem(name: "v", value: "1"),
            URLQueryItem(name: "k", value: keys.pendingText),
            URLQueryItem(name: "n", value: name),
            URLQueryItem(name: "p", value: String(port)),
            URLQueryItem(name: "a", value: localAddresses().joined(separator: ",")),
        ]
        return parts.string ?? ""
    }

    var addresses: [String] { localAddresses() }

    /// Forgets every device. Each one is told, and goes back to its pairing screen.
    func resetPairing() {
        for peer in peers.values where peer.verified { send(Wire(t: "unpair"), to: peer) }
        let all = Array(peers.values)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { all.forEach { $0.close() } }
        keys.reset()
        refreshDevices()
    }

    /// Forgets one device. If it's connected, it's told, and goes back to its pairing screen.
    func unpair(_ id: UUID) {
        let connected = peers.values.filter { $0.deviceID == id }
        connected.forEach { send(Wire(t: "unpair"), to: $0) }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { connected.forEach { $0.close() } }
        keys.remove(id)
        refreshDevices()
    }

    // MARK: Clipboard

    private func copiedHere(_ text: String, remote: Bool) {
        guard !paused else { return }
        withdrawOffer()
        let device = remote ? "iPhone or iPad" : name
        add(Clip(text: text, device: device, fromApple: true))
        broadcast(Wire(t: "clip", id: UUID().uuidString, name: device, text: text))
    }

    /// Picked from the history: back on every clipboard.
    func use(_ clip: Clip) {
        watcher.write(clip.text)
        add(Clip(text: clip.text, device: clip.device, fromApple: clip.fromApple))
        broadcast(Wire(t: "clip", id: UUID().uuidString, name: clip.device, text: clip.text))
    }

    /// A favourite: what it sends is saved without asking. Asks where, the first time.
    func setAutoAccept(_ id: UUID, _ on: Bool) {
        keys.setAuto(id, on: on)
        refreshDevices()
        if on, keys.devices.first(where: { $0.id == id })?.folder == nil { chooseSaveFolder(id) }
    }

    func chooseSaveFolder(_ id: UUID) {
        let panel = NSOpenPanel()
        panel.canChooseFiles = false
        panel.canChooseDirectories = true
        panel.canCreateDirectories = true
        panel.prompt = "Save here"
        panel.message = "Where should files from this device be saved?"
        NSApp.activate(ignoringOtherApps: true)
        if panel.runModal() == .OK, let url = panel.url { keys.setAuto(id, folder: url.path); refreshDevices() }
    }

    func clearHistory() { history.removeAll() }

    private func add(_ clip: Clip) {
        history.removeAll { $0.text == clip.text }
        history.insert(clip, at: 0)
        if history.count > 30 { history.removeLast(history.count - 30) }
    }

    // MARK: Files

    /// Copied files or folders on this Mac: offered to every device connected over Wi-Fi. Nothing is sent until
    /// one of them pastes.
    private func copiedFiles(_ urls: [URL]) {
        guard !paused else { return }
        offer(urls, push: false)
    }

    private func copiedImage(_ png: Data) {
        guard !paused, png.count <= 100_000_000 else { return }
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("DropRelay-img-\(UUID().uuidString)")
        let stamp = DateFormatter()
        stamp.dateFormat = "yyyy-MM-dd 'at' HH.mm.ss"
        let file = folder.appendingPathComponent("Image \(stamp.string(from: Date())).png")
        guard (try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)) != nil,
              (try? png.write(to: file)) != nil else { return }
        offer([file], push: false, folder: folder)
    }

    /// The Send button, and drag and drop: the other device is asked at once whether to receive.
    func sendFiles(_ urls: [URL]) { offer(urls, push: true) }

    private func offer(_ urls: [URL], push: Bool, folder: URL? = nil) {
        withdrawOffer()
        let targets = reachable().filter { !$0.overBluetooth }
        guard !targets.isEmpty else {
            if push { note(reachable().isEmpty ? "No device is connected." : "Files need Wi-Fi: Bluetooth is too slow.") }
            return
        }
        DispatchQueue.global().async { [self] in
            guard let staged = transfers.outbox.stage(urls, folder: folder) else { return }
            DispatchQueue.main.async { [self] in
                if !push { offered = staged.id }
                for peer in targets { send(Wire(t: "offer", id: staged.id, name: name, items: staged.items, push: push), to: peer) }
                if push { note("Asked \(targets.map(\.name).joined(separator: ", ")) to receive \(describe(staged.items))") }
            }
        }
    }

    private func withdrawOffer() {
        guard let id = offered else { return }
        offered = nil
        transfers.outbox.drop(id)
        for peer in reachable() { send(Wire(t: "retract", id: id), to: peer) }
    }

    private func note(_ text: String) {
        activity = text
        DispatchQueue.main.asyncAfter(deadline: .now() + 8) { [weak self] in if self?.activity == text { self?.activity = nil } }
    }

    private func sendToConnection(_ wire: Wire, _ id: UUID) {
        guard let peer = peers[id], peer.verified else { return }
        send(wire, to: peer)
    }

    /// Another device offers files. For a copy: put on the clipboard as promises, filled when pasted. For a send:
    /// ask now, and save to Downloads.
    private func receivedOffer(_ wire: Wire, from peer: Peer) {
        guard !paused, let id = wire.id, let list = wire.items, !list.isEmpty, list.count <= 200 else { return }
        let items = list.map { item -> WireItem in
            var clean = item
            clean.name = item.name.replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-")
            if clean.name.isEmpty || clean.name == "." || clean.name == ".." { clean.name = "File" }
            clean.size = max(0, item.size)
            return clean
        }
        let from = String((wire.name ?? peer.name).prefix(60))
        if wire.push == true {
            // A favourite device's sends are saved without asking, in the folder chosen for it.
            let favourite = keys.devices.first { $0.id == peer.deviceID && $0.auto == true }
            var folder: URL?
            if let favourite {
                var isDir: ObjCBool = false
                if let path = favourite.folder, FileManager.default.fileExists(atPath: path, isDirectory: &isDir), isDir.boolValue { folder = URL(fileURLWithPath: path) }
            }
            if favourite == nil {
                guard Ask.accept("Receive \(describe(items)) from \(from)?", detail: "It will be saved in Downloads.") else {
                    for item in items { send(Wire(t: "deny", id: id, item: item.id, err: "\(name) declined."), to: peer) }
                    return
                }
            }
            receive(items, batch: id, from: peer.id, into: folder, quiet: favourite != nil)
        } else if dav.ready && !items.contains(where: \.dir) {
            // Nothing is fetched, or even asked, until something pastes it.
            let batch = RemoteBatch(id: id, from: from, peer: peer.id, items: items)
            batch.onConsumed = { [weak self, weak batch] in
                guard let self, self.shelf === batch else { return }
                self.shelf = nil
                self.watcher.clearOurs()
            }
            batch.problem = { [weak self] text in DispatchQueue.main.async { self?.note(text) } }
            batch.onDiscard = { [weak self] in self?.dav.remove(id) }
            dav.add(batch)
            shelf = batch
            watcher.writeFiles(items.map { dav.url(batch, $0) })
        } else {
            guard Ask.accept("Receive \(describe(items)) from \(from)?", detail: "It's put on the clipboard, ready to paste.") else {
                for item in items { send(Wire(t: "deny", id: id, item: item.id, err: "\(name) declined."), to: peer) }
                return
            }
            let batch = RemoteBatch(id: id, from: from, peer: peer.id, items: items)
            shelf?.discard()
            shelf = nil
            activity = "Receiving \(describe(items))…"
            TransferCard.shared.start(id, items: items, device: from, incoming: true)
            DispatchQueue.global().async { [self] in
                var urls: [URL] = []
                var failure: String?
                try? FileManager.default.createDirectory(at: batch.folder, withIntermediateDirectories: true)
                for item in items {
                    switch transfers.fetch(batch: id, item: item, from: peer.id) {
                    case .failure(let error): failure = error.text
                    case .success(let temporary):
                        let destination = batch.folder.appendingPathComponent(item.name)
                        do { try Transfers.place(temporary, as: item, at: destination); urls.append(destination) }
                        catch { failure = "Couldn't keep \(item.name)." }
                    }
                    if failure != nil { break }
                }
                DispatchQueue.main.async { [self] in
                    if let failure { batch.discard(); return note(failure) }
                    activity = nil
                    shelf = batch
                    watcher.writeFiles(urls)
                    // Finder can't say when it has pasted, so the copy is taken back off after ten minutes.
                    DispatchQueue.main.asyncAfter(deadline: .now() + 600) { [weak self] in
                        guard let self, self.shelf === batch else { return }
                        self.shelf = nil
                        self.watcher.clearOurs()
                    }
                }
            }
        }
    }

    private func receive(_ items: [WireItem], batch: String, from peer: UUID, into folder: URL? = nil, quiet: Bool = false) {
        activity = "Receiving \(describe(items))…"
        TransferCard.shared.start(batch, items: items, device: peers[peer]?.name ?? "your device", incoming: true)
        DispatchQueue.global().async { [self] in
            var saved: [URL] = []
            var failure: String?
            for item in items {
                switch transfers.fetch(batch: batch, item: item, from: peer) {
                case .failure(let error): failure = error.text
                case .success(let temporary):
                    let destination = Transfers.downloadsURL(for: item.name, in: folder)
                    do { try Transfers.place(temporary, as: item, at: destination); saved.append(destination) }
                    catch { failure = "Couldn't save \(item.name) in Downloads." }
                }
                if failure != nil { break }
            }
            DispatchQueue.main.async { [self] in
                if let failure { note(failure) }
                else {
                    note("Saved \(describe(items)) in \(saved.first?.deletingLastPathComponent().lastPathComponent ?? "Downloads")")
                    if !quiet { NSWorkspace.shared.activateFileViewerSelecting(saved) }
                }
            }
        }
    }

    // MARK: Pairing by code

    /// A device without a camera asks to pair. See Pairer in the Android app for the other half.
    private func pairingFrame(_ data: Data, from peer: Peer) {
        guard !peer.verified, !peer.pairing, let wire = try? decoder.decode(Wire.self, from: data), wire.fresh,
              wire.t == "pair-hello", let theirText = wire.pub, let theirs = Data(base64Encoded: theirText),
              let theirKey = try? P256.KeyAgreement.PublicKey(derRepresentation: theirs) else {
            peer.close()
            return
        }
        // One at a time, so nobody can bury a real request under fake ones.
        guard request == nil else {
            sendPlain(Wire(t: "pair-no"), to: peer)
            peer.close()
            return
        }
        let mine = P256.KeyAgreement.PrivateKey()
        guard let shared = try? mine.sharedSecretFromKeyAgreement(with: theirKey) else { peer.close(); return }
        let secret = shared.withUnsafeBytes { Data($0) }
        let ours = mine.publicKey.derRepresentation
        peer.pairing = true
        sendPlain(Wire(t: "pair-offer", name: name, pub: ours.base64EncodedString()), to: peer)
        let request = PairRequest(device: String((wire.name ?? "Android device").prefix(60)), code: pairCode(secret, mac: ours, device: theirs), peer: peer, secret: secret)
        self.request = request
        PairWindow.show(self)
        DispatchQueue.main.asyncAfter(deadline: .now() + 300) { [weak self] in
            if self?.request?.id == request.id { self?.declinePairing() }
        }
    }

    func acceptPairing() {
        guard let request else { return }
        self.request = nil
        let key = SymmetricKey(data: SHA256.hash(data: Data("droprelay-pair-key".utf8) + request.secret))
        let device = keys.add(name: request.device)
        refreshDevices()
        guard let box = try? AES.GCM.seal(device.key, using: key).combined else { request.peer.close(); return }
        sendPlain(Wire(t: "pair-key", box: box.base64EncodedString()), to: request.peer)
        paired(request.device)
        // The device reconnects as itself straight away.
        DispatchQueue.main.asyncAfter(deadline: .now() + 2) { request.peer.close() }
    }

    func declinePairing() {
        guard let request else { return }
        self.request = nil
        sendPlain(Wire(t: "pair-no"), to: request.peer)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { request.peer.close() }
        // Nothing more to do in the window: not the QR code again.
        PairWindow.close()
    }

    private func sendPlain(_ wire: Wire, to peer: Peer) {
        guard let data = try? encoder.encode(wire) else { return }
        peer.send(data, plain: true)
    }

    /// Lets devices reach this Mac over Bluetooth when they can't over Wi-Fi.
    @Published var useBluetooth = UserDefaults.standard.object(forKey: "bluetooth") as? Bool ?? true {
        didSet {
            UserDefaults.standard.set(useBluetooth, forKey: "bluetooth")
            if useBluetooth { startBluetooth() } else { bluetooth?.stop(); bluetooth = nil; bluetoothProblem = nil }
        }
    }

    private func startBluetooth() {
        guard bluetooth == nil else { return }
        let bluetooth = BluetoothServer(name: name)
        bluetooth.onConnection = { [weak self] peer in DispatchQueue.main.async { self?.adopt(peer) } }
        bluetooth.onState = { [weak self] message in DispatchQueue.main.async { self?.bluetoothProblem = message; self?.objectWillChange.send() } }
        bluetooth.start()
        self.bluetooth = bluetooth
    }

    /// Shown in the panel, under any network problem.
    var bluetoothNote: String? { useBluetooth ? bluetoothProblem : nil }

    // MARK: Network

    private func listen() {
        let server = Server(port: port, name: name)
        server.onConnection = { [weak self] peer in DispatchQueue.main.async { self?.adopt(peer) } }
        server.onState = { [weak self] ok, message in
            DispatchQueue.main.async { self?.listening = ok; self?.problem = message }
        }
        do {
            try server.start()
            self.server = server
        } catch {
            problem = "Couldn't listen on port \(port): \(error.localizedDescription)"
        }
    }

    private func adopt(_ peer: Peer) {
        peer.onFrame = { [weak self] peer, data, plain in
            DispatchQueue.main.async { plain ? self?.pairingFrame(data, from: peer) : self?.received(data, from: peer) }
        }
        peer.onClose = { [weak self] peer in DispatchQueue.main.async { self?.drop(peer) } }
        peers[peer.id] = peer
        peer.start()
        // Something that connects without proving it has the key doesn't get to stay.
        // Pairing by code waits for the person, so it gets five minutes instead.
        DispatchQueue.main.asyncAfter(deadline: .now() + 10) { [weak peer] in
            if let peer, !peer.verified, !peer.pairing { peer.close() }
        }
    }

    private func drop(_ peer: Peer) {
        if request?.peer === peer { request = nil }
        transfers.peerClosed(peer.id)
        if shelf?.peer == peer.id { shelf = nil; watcher.clearOurs() }
        peers[peer.id] = nil
        refreshDevices()
    }

    private func received(_ data: Data, from peer: Peer) {
        // The first message shows which device this is, by which key opens it. After that, only that key will do.
        // Anything that doesn't open, or is stale, ends the connection.
        var plain: Data?
        if let key = peer.key {
            plain = keys.open(data, with: key)
        } else if let found = keys.identify(data) {
            peer.key = found.key
            peer.deviceID = found.device?.id
            plain = found.plain
        }
        guard let plain, let wire = try? decoder.decode(Wire.self, from: plain), wire.fresh else {
            peer.close()
            return
        }
        switch wire.t {
        case "hello":
            let deviceName = String((wire.name ?? "Android").prefix(60))
            send(Wire(t: "hello", name: name, nonce: wire.nonce), to: peer)
            guard let id = peer.deviceID else {
                // It used the QR code's key: it becomes a paired device with a key of its own, and reconnects
                // with that. The QR code changes, so the old one can't be used again.
                let device = keys.add(name: deviceName)
                keys.replacePending()
                send(Wire(t: "rekey", box: Keyring.text(device.key)), to: peer)
                DispatchQueue.main.asyncAfter(deadline: .now() + 1) { peer.close() }
                paired(deviceName)
                refreshDevices()
                objectWillChange.send()
                return
            }
            peer.verified = true
            peer.name = deviceName
            // A device keeps one connection at a time, so any other one it has here is dead. A device whose Wi-Fi went off
            // just goes quiet, rather than hanging up, and the Mac would otherwise keep sending to it there for minutes
            // instead of over the Bluetooth connection it just opened.
            for other in peers.values where other !== peer && other.deviceID == id { other.close() }
            keys.rename(id, to: deviceName)
            refreshDevices()
        case "clip":
            guard peer.verified, !paused, let text = wire.text, !text.isEmpty, let id = wire.id, !seen.contains(id) else { return }
            seen.append(id)
            if seen.count > 200 { seen.removeFirst(100) }
            watcher.write(text)
            add(Clip(text: text, device: peer.name, fromApple: false))
            // On to any other Android devices.
            for other in reachable() where other.deviceID != peer.deviceID { send(wire, to: other) }
        case "offer":
            guard peer.verified else { return }
            receivedOffer(wire, from: peer)
        case "retract":
            guard peer.verified, let id = wire.id, shelf?.id == id else { return }
            shelf = nil
            watcher.clearOurs()
        case "want": if peer.verified { transfers.serve(wire, from: peer.id) }
        case "chunk": if peer.verified { transfers.chunk(wire, from: peer.id) }
        case "ack": if peer.verified { transfers.ack(wire) }
        case "cancel": if peer.verified { transfers.cancel(wire) }
        case "deny":
            guard peer.verified else { return }
            if !transfers.deny(wire), let text = wire.err { note(text) }
        default:
            break
        }
    }

    private func send(_ wire: Wire, to peer: Peer) {
        guard let key = peer.key, let plain = try? encoder.encode(wire), let sealed = keys.seal(plain, with: key) else { return }
        peer.send(sealed)
    }

    private func broadcast(_ wire: Wire) {
        for peer in reachable() { send(wire, to: peer) }
    }

    /// One connection for each device: Wi-Fi when it has it, Bluetooth when that's all there is.
    private func reachable() -> [Peer] {
        var best: [UUID: Peer] = [:]
        var loose: [Peer] = []
        for peer in peers.values where peer.verified {
            guard let id = peer.deviceID else { loose.append(peer); continue }
            if let current = best[id], !current.overBluetooth { continue }
            best[id] = peer
        }
        return Array(best.values) + loose
    }

    private func refreshDevices() {
        let live = peers.values.filter(\.verified)
        let connected = Set(live.compactMap(\.deviceID))
        // Over Bluetooth only if it has no Wi-Fi connection as well.
        let wifi = Set(live.filter { !$0.overBluetooth }.compactMap(\.deviceID))
        devices = keys.devices.map {
            Device(id: $0.id, name: $0.name, connected: connected.contains($0.id), overBluetooth: connected.contains($0.id) && !wifi.contains($0.id), auto: $0.auto ?? false, folder: $0.folder)
        }
    }
}

/// Six digits from the shared secret and both public keys. The Android app works them out the same way.
func pairCode(_ secret: Data, mac: Data, device: Data) -> String {
    let hash = Array(SHA256.hash(data: Data("droprelay-pair-code".utf8) + secret + mac + device))
    let n = (UInt32(hash[0]) << 24 | UInt32(hash[1]) << 16 | UInt32(hash[2]) << 8 | UInt32(hash[3])) % 1_000_000
    let digits = String(format: "%06d", n)
    return "\(digits.prefix(3)) \(digits.suffix(3))"
}

/// This Mac's IPv4 addresses on Wi-Fi and Ethernet, for devices that can't find it through Bonjour.
func localAddresses() -> [String] {
    var result: [String] = []
    var list: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&list) == 0, let first = list else { return [] }
    defer { freeifaddrs(list) }
    for pointer in sequence(first: first, next: { $0.pointee.ifa_next }) {
        let entry = pointer.pointee
        guard let address = entry.ifa_addr, address.pointee.sa_family == UInt8(AF_INET),
              entry.ifa_flags & UInt32(IFF_UP) != 0, entry.ifa_flags & UInt32(IFF_LOOPBACK) == 0 else { continue }
        let interface = String(cString: entry.ifa_name)
        guard interface.hasPrefix("en") || interface.hasPrefix("bridge") else { continue }
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        if getnameinfo(address, socklen_t(address.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
            result.append(String(cString: host))
        }
    }
    return result
}
