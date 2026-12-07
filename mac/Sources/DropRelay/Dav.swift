import Foundation
import Network

/// Makes a paste in Finder the thing that asks and fetches.
///
/// Finder pastes ordinary files, and macOS doesn't say when one has been read. So DropRelay runs a tiny read-only
/// WebDAV server, only on this Mac (127.0.0.1, behind a random path), and mounts it with macOS's own `mount_webdav`.
/// Files another device offered are put on the clipboard at paths on that mount. They look like ordinary files, but
/// nothing is behind them until Finder reads one: that read is the paste. It then shows "Receive … ?", fetches the
/// file from the other device while Finder waits, and serves it. Once every file has been read, the offer is gone.
///
/// If the mount can't be made, the app falls back to fetching when the offer is accepted (see `Relay`).
final class Dav {
    private let transfers: Transfers
    private let queue = DispatchQueue(label: "droprelay.dav")
    private let token = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
    private var listener: NWListener?
    private let lock = NSLock()
    private var batches: [String: RemoteBatch] = [:]
    private(set) var ready = false
    let mountPoint: URL

    init(transfers: Transfers) {
        self.transfers = transfers
        mountPoint = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("DropRelay/mount", isDirectory: true)
    }

    // MARK: Offers

    func add(_ batch: RemoteBatch) { lock.lock(); batches[batch.id] = batch; lock.unlock() }
    func remove(_ id: String) { lock.lock(); batches[id] = nil; lock.unlock() }
    private func batch(_ id: String) -> RemoteBatch? { lock.lock(); defer { lock.unlock() }; return batches[id] }

    /// Where an item appears on the mount.
    func url(_ batch: RemoteBatch, _ item: WireItem) -> URL {
        mountPoint.appendingPathComponent(batch.id).appendingPathComponent(item.name)
    }

    // MARK: Start and stop

    /// Starts the server and mounts it. Blocks for a moment: call it off the main thread.
    func start() {
        stop()
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        guard let listener = try? NWListener(using: params) else { return }
        let up = DispatchSemaphore(value: 0)
        listener.stateUpdateHandler = { if case .ready = $0 { up.signal() } }
        listener.newConnectionHandler = { [weak self] in self?.accept($0) }
        listener.start(queue: queue)
        self.listener = listener
        guard up.wait(timeout: .now() + 3) == .success, let port = listener.port?.rawValue else { return }
        try? FileManager.default.createDirectory(at: mountPoint, withIntermediateDirectories: true)
        // A leftover mount from a crashed run would block this one.
        _ = try? Transfers.run("/sbin/umount", ["-f", mountPoint.path])
        do {
            try Transfers.run("/sbin/mount_webdav", ["-S", "-o", "nobrowse", "-v", "DropRelay", "http://127.0.0.1:\(port)/\(token)/", mountPoint.path])
            ready = true
            // Looking inside makes macOS ask, once, whether DropRelay may use network volumes. Without that
            // permission, files on this mount can't be put on the clipboard for other apps.
            _ = try? FileManager.default.contentsOfDirectory(atPath: mountPoint.path)
        } catch { ready = false }
    }

    func stop() {
        if ready { _ = try? Transfers.run("/sbin/umount", ["-f", mountPoint.path]) }
        ready = false
        listener?.cancel()
        listener = nil
    }

    // MARK: HTTP

    private struct Request {
        var method = ""
        var path = ""
        var headers: [String: String] = [:]
    }

    private func accept(_ connection: NWConnection) {
        connection.start(queue: queue)
        read(connection, Data())
    }

    private func read(_ connection: NWConnection, _ buffer: Data) {
        // A request is its header block; a body, if there is one (PROPFIND has a small XML one), is read and ignored.
        if let end = buffer.range(of: Data("\r\n\r\n".utf8)) {
            let head = String(decoding: buffer[..<end.lowerBound], as: UTF8.self)
            var request = Request()
            let lines = head.components(separatedBy: "\r\n")
            let first = lines[0].split(separator: " ")
            guard first.count >= 2 else { return connection.cancel() }
            request.method = String(first[0])
            request.path = String(first[1])
            for line in lines.dropFirst() {
                if let colon = line.firstIndex(of: ":") {
                    request.headers[line[..<colon].lowercased()] = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
                }
            }
            let bodyLength = Int(request.headers["content-length"] ?? "0") ?? 0
            let have = buffer.count - end.upperBound
            if have >= bodyLength {
                let rest = Data(buffer[(end.upperBound + bodyLength)...])
                // Blocking work (the prompt, the fetch) runs off the network queue.
                DispatchQueue.global().async { [self] in
                    handle(request, connection) { [self] keep in
                        if keep { queue.async { self.read(connection, rest) } } else { connection.cancel() }
                    }
                }
                return
            }
        }
        guard buffer.count < 1_000_000 else { return connection.cancel() }
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, done, error in
            guard let self, let data, error == nil else { return connection.cancel() }
            self.read(connection, buffer + data)
            _ = done
        }
    }

    private func respond(_ connection: NWConnection, _ status: String, _ headers: [String: String] = [:], body: Data = Data(), sendBody: Bool = true, then: @escaping (Bool) -> Void) {
        var head = "HTTP/1.1 \(status)\r\n"
        var all = headers
        all["Content-Length"] = all["Content-Length"] ?? String(body.count)
        all["Connection"] = "keep-alive"
        for (key, value) in all { head += "\(key): \(value)\r\n" }
        head += "\r\n"
        connection.send(content: Data(head.utf8) + (sendBody ? body : Data()), completion: .contentProcessed { then($0 == nil) })
    }

    // MARK: Requests

    private func handle(_ request: Request, _ connection: NWConnection, _ done: @escaping (Bool) -> Void) {
        let parts = (request.path.components(separatedBy: "?")[0].removingPercentEncoding ?? "").split(separator: "/").map(String.init)
        guard parts.first == token else { return respond(connection, "404 Not Found", then: done) }
        let rest = Array(parts.dropFirst())
        switch request.method {
        case "OPTIONS":
            respond(connection, "200 OK", ["DAV": "1", "Allow": "OPTIONS, GET, HEAD, PROPFIND", "MS-Author-Via": "DAV"], then: done)
        case "PROPFIND":
            propfind(rest, depth: request.headers["depth"] ?? "1", connection, done)
        case "GET", "HEAD":
            guard rest.count == 2, let batch = batch(rest[0]), let item = batch.items.first(where: { $0.name == rest[1] }) else {
                return respond(connection, "404 Not Found", then: done)
            }
            serve(batch, item, request, head: request.method == "HEAD", connection, done)
        default:
            respond(connection, "405 Method Not Allowed", ["Allow": "OPTIONS, GET, HEAD, PROPFIND"], then: done)
        }
    }

    private static func escape(_ text: String) -> String {
        text.replacingOccurrences(of: "&", with: "&amp;").replacingOccurrences(of: "<", with: "&lt;").replacingOccurrences(of: ">", with: "&gt;")
    }

    private func propfind(_ rest: [String], depth: String, _ connection: NWConnection, _ done: @escaping (Bool) -> Void) {
        let when = Dav.httpDate(Date())
        func entry(_ path: [String], size: Int64?) -> String {
            let href = "/" + ([token] + path).map { $0.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? $0 }.joined(separator: "/") + (size == nil ? "/" : "")
            let name = Dav.escape(path.last ?? "")
            let kind = size == nil ? "<D:resourcetype><D:collection/></D:resourcetype>"
                : "<D:resourcetype/><D:getcontentlength>\(size!)</D:getcontentlength><D:getcontenttype>application/octet-stream</D:getcontenttype>"
            return "<D:response><D:href>\(href)</D:href><D:propstat><D:prop><D:displayname>\(name)</D:displayname>\(kind)"
                + "<D:getlastmodified>\(when)</D:getlastmodified><D:creationdate>2024-01-01T00:00:00Z</D:creationdate></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
        }
        var xml = ""
        switch rest.count {
        case 0:
            xml += entry([], size: nil)
            lock.lock(); let ids = Array(batches.keys); lock.unlock()
            if depth != "0" { for id in ids { xml += entry([id], size: nil) } }
        case 1:
            guard let batch = batch(rest[0]) else { return respond(connection, "404 Not Found", then: done) }
            xml += entry(rest, size: nil)
            if depth != "0" { for item in batch.items { xml += entry([batch.id, item.name], size: item.size) } }
        case 2:
            guard let batch = batch(rest[0]), let item = batch.items.first(where: { $0.name == rest[1] }) else { return respond(connection, "404 Not Found", then: done) }
            xml += entry([batch.id, item.name], size: item.size)
        default:
            return respond(connection, "404 Not Found", then: done)
        }
        let body = Data("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">\(xml)</D:multistatus>".utf8)
        respond(connection, "207 Multi-Status", ["Content-Type": "application/xml; charset=utf-8"], body: body, then: done)
    }

    /// The paste. Asks, once for the whole offer, fetches the file, then serves it (with ranges, which the mount asks for).
    private func serve(_ batch: RemoteBatch, _ item: WireItem, _ request: Request, head: Bool, _ connection: NWConnection, _ done: @escaping (Bool) -> Void) {
        // A HEAD says how big it is without starting anything.
        if head { return respond(connection, "200 OK", ["Content-Length": String(item.size), "Accept-Ranges": "bytes", "Content-Type": "application/octet-stream"], sendBody: false, then: done) }
        guard let file = ensure(batch, item) else { return respond(connection, "403 Forbidden", then: done) }
        var start: Int64 = 0, end = item.size - 1
        var status = "200 OK"
        var headers = ["Accept-Ranges": "bytes", "Content-Type": "application/octet-stream"]
        if let range = request.headers["range"], range.hasPrefix("bytes=") {
            let bounds = range.dropFirst(6).split(separator: "-", omittingEmptySubsequences: false)
            if bounds.count == 2 {
                if let a = Int64(bounds[0]) { start = a; if let b = Int64(bounds[1]) { end = min(b, item.size - 1) } }
                else if let n = Int64(bounds[1]) { start = max(0, item.size - n) }
            }
            guard start <= end, start < item.size else { return respond(connection, "416 Range Not Satisfiable", ["Content-Range": "bytes */\(item.size)"], then: done) }
            status = "206 Partial Content"
            headers["Content-Range"] = "bytes \(start)-\(end)/\(item.size)"
        }
        let length = max(0, end - start + 1)
        headers["Content-Length"] = String(length)
        var header = "HTTP/1.1 \(status)\r\n"
        for (key, value) in headers { header += "\(key): \(value)\r\n" }
        header += "\r\n"
        guard let handle = try? FileHandle(forReadingFrom: file) else { return respond(connection, "500 Internal Server Error", then: done) }
        try? handle.seek(toOffset: UInt64(start))
        var left = length
        func next(_ first: Bool) {
            let size = Int(min(left, 1 << 20))
            let data = size > 0 ? ((try? handle.read(upToCount: size)) ?? Data()) : Data()
            left -= Int64(data.count)
            let finished = left <= 0 || data.isEmpty
            let out = first ? Data(header.utf8) + data : data
            connection.send(content: out, completion: .contentProcessed { error in
                if error != nil || finished {
                    try? handle.close()
                    if error == nil, end >= item.size - 1, left <= 0 { self.finishedReading(batch, item) }
                    done(error == nil)
                } else { next(false) }
            })
        }
        next(true)
    }

    /// Asks (the first time for this offer), then fetches. Nil if declined or it failed. One at a time per offer.
    private func ensure(_ batch: RemoteBatch, _ item: WireItem) -> URL? {
        batch.gate.lock(); defer { batch.gate.unlock() }
        if let cached = batch.cache[item.id] { return cached }
        if !batch.approved {
            guard Ask.accept("Receive \(describe(batch.items)) from \(batch.from)?") else { return nil }
            batch.approved = true
        }
        try? FileManager.default.createDirectory(at: batch.folder, withIntermediateDirectories: true)
        TransferCard.shared.start(batch.id, items: batch.items, device: batch.from, incoming: true)
        switch transfers.fetch(batch: batch.id, item: item, from: batch.peer) {
        case .failure(let error):
            batch.problem?(error.text)
            return nil
        case .success(let temporary):
            let kept = batch.folder.appendingPathComponent(item.id)
            guard (try? FileManager.default.moveItem(at: temporary, to: kept)) != nil else { return nil }
            try? FileManager.default.removeItem(at: temporary.deletingLastPathComponent())
            batch.cache[item.id] = kept
            return kept
        }
    }

    /// The whole file has been read: that's one paste of it. When every file has been, the offer is used up.
    private func finishedReading(_ batch: RemoteBatch, _ item: WireItem) {
        batch.gate.lock()
        batch.read.insert(item.id)
        let all = batch.read.count == batch.items.count
        batch.gate.unlock()
        if all { DispatchQueue.main.async { batch.onConsumed?() } }
    }

    private static func httpDate(_ date: Date) -> String {
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.timeZone = TimeZone(identifier: "GMT")
        format.dateFormat = "EEE, dd MMM yyyy HH:mm:ss 'GMT'"
        return format.string(from: date)
    }
}
