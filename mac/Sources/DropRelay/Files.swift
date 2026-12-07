import AppKit
import CryptoKit
import UniformTypeIdentifiers

// Everything about moving files, folders and images between devices.
//
// Nothing here is sent up front. A copy becomes an *offer* (names and sizes only). The device that wants the
// data asks for it when the person pastes, and the sender then streams it in sealed chunks, a few at a time:
// the receiver acknowledges each chunk, so a slow disk or Wi-Fi never piles up in memory.

let chunkSize = 192 * 1024
let sendWindow = 16

func sizeText(_ bytes: Int64) -> String { ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file) }

/// One thing in an offer. A folder (or an app) travels as a zip, and `size` is then only an estimate.
struct WireItem: Codable, Equatable {
    var id: String
    var name: String
    var size: Int64
    var dir: Bool
}

/// Said in the confirmation: "photo.jpg (4 MB)", "Notes (folder, about 2 MB)", "3 items (12 MB)".
func describe(_ items: [WireItem]) -> String {
    let total = items.reduce(Int64(0)) { $0 + $1.size }
    if items.count == 1, let item = items.first {
        return "\(item.name) (\(item.dir ? "folder, about " : "")\(sizeText(item.size)))"
    }
    return "\(items.count) items (\(sizeText(total)))"
}

struct TransferError: Error { let text: String }

// MARK: Asking

enum Ask {
    /// "Receive photo.jpg (4 MB) from Thor?" Accept is the default button, so Enter accepts. Callable from any thread.
    static func accept(_ question: String, detail: String? = nil) -> Bool {
        let run = { () -> Bool in
            NSApp.activate(ignoringOtherApps: true)
            let alert = NSAlert()
            alert.messageText = question
            alert.informativeText = detail ?? ""
            alert.icon = NSApp.applicationIconImage
            alert.addButton(withTitle: "Accept")
            alert.addButton(withTitle: "Decline")
            return alert.runModal() == .alertFirstButtonReturn
        }
        return Thread.isMainThread ? run() : DispatchQueue.main.sync(execute: run)
    }
}

// MARK: What this Mac offers

/// Copies waiting for another device to ask for them. Files stay where they are; only images taken from the
/// clipboard are written out (to a temporary folder), since the clipboard can change before they're asked for.
final class Outbox {
    struct Entry {
        let url: URL
        let item: WireItem
    }

    private let lock = NSLock()
    private var batches: [(id: String, at: Date, entries: [String: Entry], folder: URL?)] = []

    init() {
        // Leftovers from a run that was killed.
        let temp = FileManager.default.temporaryDirectory
        for url in (try? FileManager.default.contentsOfDirectory(at: temp, includingPropertiesForKeys: nil)) ?? []
        where url.lastPathComponent.hasPrefix("DropRelay-") { try? FileManager.default.removeItem(at: url) }
    }

    /// Returns nil if nothing could be read.
    func stage(_ urls: [URL], folder: URL? = nil) -> (id: String, items: [WireItem])? {
        var entries: [String: Entry] = [:]
        var items: [WireItem] = []
        for url in urls.prefix(200) {
            var isDir: ObjCBool = false
            guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir) else { continue }
            let size = isDir.boolValue ? Outbox.folderSize(url) : ((try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? Int64) ?? 0)
            let item = WireItem(id: UUID().uuidString, name: url.lastPathComponent, size: size, dir: isDir.boolValue)
            entries[item.id] = Entry(url: url, item: item)
            items.append(item)
        }
        guard !items.isEmpty else { return nil }
        let id = UUID().uuidString
        lock.lock()
        batches.append((id, Date(), entries, folder))
        // Old offers go; a copy nobody asked for in half an hour isn't going to be.
        while batches.count > 6 || (batches.first.map { Date().timeIntervalSince($0.at) > 1800 } ?? false) {
            if let old = batches.first?.folder { try? FileManager.default.removeItem(at: old) }
            batches.removeFirst()
        }
        lock.unlock()
        return (id, items)
    }

    /// Everything in one offer, for the progress card.
    func items(batch: String) -> [WireItem] {
        lock.lock(); defer { lock.unlock() }
        return batches.first { $0.id == batch }?.entries.values.map(\.item) ?? []
    }

    func entry(batch: String, item: String) -> Entry? {
        lock.lock(); defer { lock.unlock() }
        return batches.first { $0.id == batch }?.entries[item]
    }

    func drop(_ id: String) {
        lock.lock(); defer { lock.unlock() }
        if let i = batches.firstIndex(where: { $0.id == id }) {
            if let folder = batches[i].folder { try? FileManager.default.removeItem(at: folder) }
            batches.remove(at: i)
        }
    }

    /// Roughly how big a folder is, so the other device can say so. Stops counting after a couple of seconds.
    static func folderSize(_ url: URL) -> Int64 {
        let start = Date()
        var total: Int64 = 0
        let walker = FileManager.default.enumerator(at: url, includingPropertiesForKeys: [.totalFileAllocatedSizeKey, .isRegularFileKey])
        while let file = walker?.nextObject() as? URL {
            let values = try? file.resourceValues(forKeys: [.totalFileAllocatedSizeKey, .isRegularFileKey])
            if values?.isRegularFile == true { total += Int64(values?.totalFileAllocatedSize ?? 0) }
            if Date().timeIntervalSince(start) > 2 { break }
        }
        return total
    }
}

// MARK: The engine

/// Serves what this Mac offered, and fetches what other devices offered. Safe to call from any thread.
final class Transfers {
    let outbox = Outbox()
    /// Sends a message to one connection. Set by `Relay`.
    var send: ((Wire, UUID) -> Void)?
    /// What a connection's device is called, for the progress card. Set by `Relay`.
    var deviceName: ((UUID) -> String)?
    private let card = TransferCard.shared

    private final class Serving {
        let peer: UUID
        let cond = NSCondition()
        var acked = 0
        var cancelled = false
        /// How much is being sent (a folder's zip, once made), and the last chunk's number once it's gone.
        var size: Int64
        var lastSeq = -1
        init(peer: UUID, size: Int64) { self.peer = peer; self.size = size }
    }

    private final class Download {
        let peer: UUID
        let file: URL
        let size: Int64
        let dir: Bool
        var handle: FileHandle?
        var hasher = SHA256()
        var received: Int64 = 0
        var next = 0
        var error: String?
        var activity = Date()
        let finished = DispatchSemaphore(value: 0)
        init(peer: UUID, file: URL, size: Int64, dir: Bool) { self.peer = peer; self.file = file; self.size = size; self.dir = dir }
    }

    private let lock = NSLock()
    private var serving: [String: Serving] = [:]
    private var downloads: [String: Download] = [:]
    private let io = DispatchQueue(label: "droprelay.io")

    // MARK: Sending what we offered

    /// The other device pasted: stream it.
    func serve(_ wire: Wire, from peer: UUID) {
        guard let batch = wire.id, let item = wire.item, let entry = outbox.entry(batch: batch, item: item) else {
            send?(Wire(t: "deny", id: wire.id, item: wire.item, err: "That's no longer available. Copy it again."), peer)
            return
        }
        let key = "\(batch)/\(item)"
        let state = Serving(peer: peer, size: entry.item.size)
        lock.lock(); serving[key] = state; lock.unlock()
        card.start(batch, items: outbox.items(batch: batch), device: deviceName?(peer) ?? "your device", incoming: false)
        Thread.detachNewThread { [self] in
            var scratch: URL?
            var sentAll = false
            defer {
                // Once all of it has gone, it waits for the last acknowledgement (see `ack`).
                if !sentAll { lock.lock(); serving[key] = nil; lock.unlock() }
                if let scratch { try? FileManager.default.removeItem(at: scratch) }
            }
            do {
                var source = entry.url
                if entry.item.dir {
                    let folder = FileManager.default.temporaryDirectory.appendingPathComponent("DropRelay-zip-\(UUID().uuidString)")
                    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                    scratch = folder
                    source = folder.appendingPathComponent("folder.zip")
                    try Transfers.run("/usr/bin/ditto", ["-c", "-k", "--sequesterRsrc", entry.url.path, source.path])
                    if let size = (try? FileManager.default.attributesOfItem(atPath: source.path)[.size]) as? Int64 {
                        state.cond.lock(); state.size = size; state.cond.unlock()
                    }
                }
                let handle = try FileHandle(forReadingFrom: source)
                defer { try? handle.close() }
                var seq = 0
                var hasher = SHA256()
                while true {
                    state.cond.lock()
                    while !state.cancelled && seq - state.acked >= sendWindow {
                        // A device that stops acknowledging for a minute is gone.
                        if !state.cond.wait(until: Date().addingTimeInterval(60)) { state.cancelled = true }
                    }
                    let stop = state.cancelled
                    state.cond.unlock()
                    if stop { return }
                    let data = try handle.read(upToCount: chunkSize) ?? Data()
                    let last = data.count < chunkSize
                    hasher.update(data: data)
                    let sum = last ? hasher.finalize().map { String(format: "%02x", $0) }.joined() : nil
                    if last { state.cond.lock(); state.lastSeq = seq; state.cond.unlock(); sentAll = true }
                    send?(Wire(t: "chunk", id: batch, item: item, seq: seq, data: data.base64EncodedString(), last: last, sum: sum), peer)
                    if last { return }
                    seq += 1
                }
            } catch {
                send?(Wire(t: "deny", id: batch, item: item, err: "Couldn't read \(entry.item.name)."), peer)
                card.failed(batch, why: "Couldn't read \(entry.item.name).")
            }
        }
    }

    func ack(_ wire: Wire) {
        guard let batch = wire.id, let item = wire.item, let seq = wire.seq else { return }
        let key = "\(batch)/\(item)"
        lock.lock(); let state = serving[key]; lock.unlock()
        guard let state else { return }
        state.cond.lock()
        state.acked = max(state.acked, seq + 1)
        let bytes = min(Int64(state.acked) * Int64(chunkSize), state.size)
        let all = state.lastSeq >= 0 && seq >= state.lastSeq
        state.cond.broadcast()
        state.cond.unlock()
        card.progress(batch, item: item, bytes: bytes)
        if all {
            lock.lock(); serving[key] = nil; lock.unlock()
            card.itemDone(batch, item: item)
        }
    }

    /// Cancel on the Mac's card while sending: each file still going stops, and the device is told why.
    func stopServing(_ batch: String, why: String) {
        lock.lock()
        let running = serving.filter { $0.key.hasPrefix("\(batch)/") }
        running.keys.forEach { serving[$0] = nil }
        lock.unlock()
        for (key, state) in running {
            state.cond.lock(); state.cancelled = true; state.cond.broadcast(); state.cond.unlock()
            send?(Wire(t: "deny", id: batch, item: String(key.dropFirst(batch.count + 1)), err: why), state.peer)
        }
    }

    /// Cancel on the Mac's card while receiving: each file still coming stops, and the device is told.
    func cancelDownloads(_ batch: String) {
        lock.lock(); let running = downloads.filter { $0.key.hasPrefix("\(batch)/") }; lock.unlock()
        for (key, download) in running {
            send?(Wire(t: "cancel", id: batch, item: String(key.dropFirst(batch.count + 1))), download.peer)
            finish(key, error: "Cancelled")
        }
    }

    /// The other side gave up on this one.
    func cancel(_ wire: Wire) {
        guard let batch = wire.id, let item = wire.item else { return }
        let key = "\(batch)/\(item)"
        lock.lock(); let state = serving[key]; serving[key] = nil; lock.unlock()
        guard let state else { return }
        state.cond.lock(); state.cancelled = true; state.cond.broadcast(); state.cond.unlock()
        card.failed(batch, why: "Stopped on \(deviceName?(state.peer) ?? "the other device")")
    }

    // MARK: Fetching what another device offered

    /// Asks for one item and waits for all of it. Blocks, so call it off the main thread. Returns a temporary file.
    func fetch(batch: String, item: WireItem, from peer: UUID, progress: ((Int64) -> Void)? = nil) -> Result<URL, TransferError> {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("DropRelay-in-\(UUID().uuidString)")
        do { try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true) }
        catch { return .failure(TransferError(text: "Couldn't make a temporary folder.")) }
        let file = folder.appendingPathComponent("data")
        FileManager.default.createFile(atPath: file.path, contents: nil)
        let download = Download(peer: peer, file: file, size: item.size, dir: item.dir)
        download.handle = try? FileHandle(forWritingTo: file)
        let key = "\(batch)/\(item.id)"
        lock.lock(); downloads[key] = download; lock.unlock()
        send?(Wire(t: "want", id: batch, item: item.id), peer)
        // The first chunk of a folder can take a while: the sender zips it first.
        while download.finished.wait(timeout: .now() + 0.25) == .timedOut {
            let limit: TimeInterval = download.received == 0 ? 300 : 45
            if Date().timeIntervalSince(download.activity) > limit {
                send?(Wire(t: "cancel", id: batch, item: item.id), peer)
                finish(key, error: "The transfer stalled.")
                break
            }
            progress?(download.received)
            card.progress(batch, item: item.id, bytes: download.received)
        }
        lock.lock(); downloads[key] = nil; lock.unlock()
        try? download.handle?.close()
        if let error = download.error {
            try? FileManager.default.removeItem(at: folder)
            card.failed(batch, why: error)
            return .failure(TransferError(text: error))
        }
        card.itemDone(batch, item: item.id)
        return .success(file)
    }

    private func finish(_ key: String, error: String?) {
        lock.lock(); let download = downloads[key]; lock.unlock()
        guard let download, download.error == nil else { return }
        if let error { download.error = error }
        download.finished.signal()
    }

    func chunk(_ wire: Wire, from peer: UUID) {
        io.async { [self] in
            guard let batch = wire.id, let item = wire.item, let seq = wire.seq, let text = wire.data else { return }
            let key = "\(batch)/\(item)"
            lock.lock(); let download = downloads[key]; lock.unlock()
            guard let download, download.peer == peer, download.error == nil else { return }
            guard seq == download.next, let data = Data(base64Encoded: text), data.count <= chunkSize else {
                return finish(key, error: "The data arrived out of order.")
            }
            do { try download.handle?.write(contentsOf: data) } catch { return finish(key, error: "The disk is full or can't be written.") }
            download.hasher.update(data: data)
            download.next += 1
            download.received += Int64(data.count)
            download.activity = Date()
            send?(Wire(t: "ack", id: batch, item: item, seq: seq), peer)
            guard wire.last == true else { return }
            if !download.dir && download.received != download.size { return finish(key, error: "The file arrived incomplete.") }
            if let sum = wire.sum, sum != download.hasher.finalize().map({ String(format: "%02x", $0) }).joined() {
                return finish(key, error: "The copy was damaged on the way. Try again.")
            }
            finish(key, error: nil)
        }
    }

    /// The other side said no, or couldn't read it. True if we were waiting for it.
    @discardableResult
    func deny(_ wire: Wire) -> Bool {
        guard let batch = wire.id, let item = wire.item else { return false }
        let key = "\(batch)/\(item)"
        lock.lock(); let waiting = downloads[key] != nil; lock.unlock()
        finish(key, error: wire.err ?? "It couldn't be sent.")
        return waiting
    }

    /// A connection ended: anything running over it stops.
    func peerClosed(_ peer: UUID) {
        lock.lock()
        let keys = downloads.filter { $0.value.peer == peer }.map(\.key)
        let servers = serving.filter { $0.value.peer == peer }
        servers.keys.forEach { serving[$0] = nil }
        lock.unlock()
        for key in servers.keys { card.failed(String(key.prefix { $0 != "/" }), why: "The connection to the other device ended.") }
        keys.forEach { finish($0, error: "The connection to the other device ended.") }
        for server in servers.values { server.cond.lock(); server.cancelled = true; server.cond.broadcast(); server.cond.unlock() }
    }

    static func run(_ tool: String, _ arguments: [String]) throws {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: tool)
        process.arguments = arguments
        try process.run()
        process.waitUntilExit()
        guard process.terminationStatus == 0 else { throw TransferError(text: "\(tool) failed.") }
    }

    /// Puts a fetched item where it belongs. A folder arrives as a zip and is opened out there.
    static func place(_ temporary: URL, as item: WireItem, at destination: URL) throws {
        try? FileManager.default.removeItem(at: destination)
        if item.dir { try run("/usr/bin/ditto", ["-x", "-k", temporary.path, destination.path]) }
        else { try FileManager.default.moveItem(at: temporary, to: destination) }
        try? FileManager.default.removeItem(at: temporary.deletingLastPathComponent())
    }

    /// A name that isn't taken yet in Downloads: "photo.jpg", then "photo 2.jpg", and so on.
    static func downloadsURL(for name: String, in chosen: URL? = nil) -> URL {
        let folder = chosen ?? FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0]
        let base = (name as NSString).deletingPathExtension, ext = (name as NSString).pathExtension
        var url = folder.appendingPathComponent(name)
        var n = 2
        while FileManager.default.fileExists(atPath: url.path) {
            url = folder.appendingPathComponent(ext.isEmpty ? "\(base) \(n)" : "\(base) \(n).\(ext)")
            n += 1
        }
        return url
    }
}

// MARK: What another device offered, waiting on this Mac's clipboard

/// Files from another device, fetched after the person accepted, and put on the clipboard as ordinary files.
/// Finder's paste ignores file promises (only drags and some apps use them), so the fetch can't wait for the paste.
final class RemoteBatch {
    let id: String
    let from: String
    let peer: UUID
    let items: [WireItem]
    /// Where the fetched files wait, until pasted or the clipboard moves on.
    let folder = FileManager.default.temporaryDirectory.appendingPathComponent("DropRelay-paste-\(UUID().uuidString)")

    // Used when the paste itself fetches (see Dav.swift). `gate` guards these, and serialises the prompt and fetch.
    let gate = NSLock()
    var approved = false
    var cache: [String: URL] = [:]
    var read = Set<String>()
    /// Every file has been pasted.
    var onConsumed: (() -> Void)?
    /// A transfer failed while Finder was waiting.
    var problem: ((String) -> Void)?
    var onDiscard: (() -> Void)?

    init(id: String, from: String, peer: UUID, items: [WireItem]) {
        self.id = id; self.from = from; self.peer = peer; self.items = items
    }

    func discard() {
        onDiscard?()
        try? FileManager.default.removeItem(at: folder)
    }
}
