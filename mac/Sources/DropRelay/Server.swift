import Foundation
import Network

/// Listens on the local network, and tells Android devices where it is through Bonjour.
final class Server {
    let port: UInt16
    let name: String
    private let queue = DispatchQueue(label: "droprelay.net")
    private var listener: NWListener?

    var onConnection: ((Peer) -> Void)?
    var onState: ((Bool, String?) -> Void)?

    init(port: UInt16, name: String) {
        self.port = port
        self.name = name
    }

    func start() throws {
        let tcp = NWProtocolTCP.Options()
        // The OS notices a device that vanished, without either side sending anything.
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 60
        tcp.noDelay = true
        let params = NWParameters(tls: nil, tcp: tcp)
        let listener = try NWListener(using: params, on: NWEndpoint.Port(rawValue: port)!)
        listener.service = NWListener.Service(name: name, type: serviceType)
        listener.stateUpdateHandler = { [weak self] state in
            switch state {
            case .ready: self?.onState?(true, nil)
            case .failed(let error): self?.onState?(false, "Stopped listening: \(error.localizedDescription)")
            case .waiting(let error): self?.onState?(false, "Waiting for the network: \(error.localizedDescription)")
            default: break
            }
        }
        listener.newConnectionHandler = { [weak self] connection in
            guard let self else { return }
            self.onConnection?(NetPeer(connection, queue: self.queue))
        }
        listener.start(queue: queue)
        self.listener = listener
    }
}

/// One connected device. Messages are framed as a 4-byte big-endian length, then that many sealed bytes.
/// One connected device, over Wi-Fi (NetPeer) or Bluetooth (BluetoothPeer). Frames are the same either way.
class Peer {
    let id = UUID()

    /// Set once the device has shown it holds a key. Nothing is sent to it before then.
    var verified = false
    /// The key it uses, and which paired device it is.
    var key: Data?
    var deviceID: UUID?
    var name = "Android"
    var overBluetooth: Bool { false }

    /// Pairing has started on this connection, waiting for the person to accept on the Mac.
    var pairing = false

    /// The data, and whether it is a plain pairing frame (marked by the top bit of the length) rather than sealed.
    var onFrame: ((Peer, Data, Bool) -> Void)?
    var onClose: ((Peer) -> Void)?

    func start() {}
    func send(_ sealed: Data, plain: Bool = false) {}
    func close() {}
}

final class NetPeer: Peer {
    private let connection: NWConnection
    private let queue: DispatchQueue
    private var closed = false

    init(_ connection: NWConnection, queue: DispatchQueue) {
        self.connection = connection
        self.queue = queue
    }

    override func start() {
        connection.stateUpdateHandler = { [weak self] state in
            switch state {
            case .failed, .cancelled: self?.close()
            default: break
            }
        }
        connection.start(queue: queue)
        readLength()
    }

    private func readLength() {
        connection.receive(minimumIncompleteLength: 4, maximumLength: 4) { [weak self] data, _, done, error in
            guard let self else { return }
            guard error == nil, let data, data.count == 4 else { self.close(); return }
            let raw = data.reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
            let plain = raw & 0x8000_0000 != 0
            let length = Int(raw & 0x7FFF_FFFF)
            guard plain ? (1...8192).contains(length) : (29...(maxFrame + 64)).contains(length) else { self.close(); return }
            self.readBody(length, plain: plain)
            _ = done
        }
    }

    private func readBody(_ length: Int, plain: Bool) {
        connection.receive(minimumIncompleteLength: length, maximumLength: length) { [weak self] data, _, _, error in
            guard let self else { return }
            guard error == nil, let data, data.count == length else { self.close(); return }
            self.onFrame?(self, data, plain)
            if !self.closed { self.readLength() }
        }
    }

    override func send(_ sealed: Data, plain: Bool = false) {
        guard !closed else { return }
        var length = (UInt32(sealed.count) | (plain ? 0x8000_0000 : 0)).bigEndian
        let frame = Data(bytes: &length, count: 4) + sealed
        connection.send(content: frame, completion: .contentProcessed { [weak self] error in
            if error != nil { self?.close() }
        })
    }

    override func close() {
        queue.async { [weak self] in
            guard let self, !self.closed else { return }
            self.closed = true
            self.connection.cancel()
            self.onClose?(self)
        }
    }
}
