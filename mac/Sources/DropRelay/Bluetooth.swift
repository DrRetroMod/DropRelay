import CoreBluetooth
import Foundation

/// The Bluetooth service, shared with the Android app. Android writes frames to the inbox, and the Mac sends frames
/// back as notifications on the outbox. The frames are the same sealed frames as over Wi-Fi, split into pieces as
/// small as the link needs.
enum BluetoothIDs {
    static let service = CBUUID(string: "D40E0001-6B4C-4F3E-8D22-D20F1B2FC6F2")
    static let inbox = CBUUID(string: "D40E0002-6B4C-4F3E-8D22-D20F1B2FC6F2")
    static let outbox = CBUUID(string: "D40E0003-6B4C-4F3E-8D22-D20F1B2FC6F2")
}

/// Lets Android devices reach the Mac over Bluetooth when they can't over Wi-Fi: out of range of the network, on
/// another network, or on one that keeps devices apart. Only paired devices get anywhere, exactly as over Wi-Fi:
/// the first frame must open with one of their keys, and pairing itself never happens over Bluetooth.
final class BluetoothServer: NSObject, CBPeripheralManagerDelegate {
    var onConnection: ((Peer) -> Void)?
    var onState: ((String?) -> Void)?

    private let name: String
    private let queue = DispatchQueue(label: "droprelay.bluetooth")
    private var manager: CBPeripheralManager?
    private var outbox: CBMutableCharacteristic?
    private var peers: [UUID: BluetoothPeer] = [:]
    /// Devices that didn't prove they hold a key are ignored for a minute, rather than retried on every write.
    private var refused: [UUID: Date] = [:]

    init(name: String) { self.name = name }

    func start() {
        guard manager == nil else { return }
        manager = CBPeripheralManager(delegate: self, queue: queue)
    }

    func stop() {
        queue.async {
            self.peers.values.forEach { $0.close() }
            self.manager?.stopAdvertising()
            self.manager?.removeAllServices()
            self.manager = nil
        }
    }

    func peripheralManagerDidUpdateState(_ manager: CBPeripheralManager) {
        switch manager.state {
        case .poweredOn:
            let inbox = CBMutableCharacteristic(type: BluetoothIDs.inbox, properties: [.write, .writeWithoutResponse], value: nil, permissions: [.writeable])
            let outbox = CBMutableCharacteristic(type: BluetoothIDs.outbox, properties: [.notify], value: nil, permissions: [.readable])
            self.outbox = outbox
            let service = CBMutableService(type: BluetoothIDs.service, primary: true)
            service.characteristics = [inbox, outbox]
            manager.removeAllServices()
            manager.add(service)
            onState?(nil)
        case .unauthorized:
            onState?("Bluetooth isn't allowed for DropRelay. Allow it in System Settings › Privacy & Security › Bluetooth.")
        default:
            peers.values.forEach { $0.close() }
            onState?(nil)
        }
    }

    func peripheralManager(_ manager: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        guard error == nil else { return }
        manager.startAdvertising([
            CBAdvertisementDataServiceUUIDsKey: [BluetoothIDs.service],
            CBAdvertisementDataLocalNameKey: String(name.prefix(20)),
        ])
    }

    private func peer(for central: CBCentral) -> BluetoothPeer? {
        if let peer = peers[central.identifier] { return peer }
        if let until = refused[central.identifier], until > Date() { return nil }
        let peer = BluetoothPeer(central: central, server: self)
        peers[central.identifier] = peer
        onConnection?(peer)
        return peer
    }

    func peripheralManager(_ manager: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        _ = peer(for: central)
    }

    func peripheralManager(_ manager: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        peers[central.identifier]?.close()
    }

    func peripheralManager(_ manager: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        for request in requests where request.characteristic.uuid == BluetoothIDs.inbox {
            if let value = request.value { peer(for: request.central)?.received(value) }
        }
        if let first = requests.first { manager.respond(to: first, withResult: .success) }
    }

    func peripheralManagerIsReady(toUpdateSubscribers manager: CBPeripheralManager) {
        peers.values.forEach { $0.flush() }
    }

    /// False when the queue is full: the peer waits for peripheralManagerIsReady and tries again.
    fileprivate func push(_ piece: Data, to central: CBCentral) -> Bool {
        guard let manager, let outbox else { return true }
        return manager.updateValue(piece, for: outbox, onSubscribedCentrals: [central])
    }

    fileprivate func forget(_ peer: BluetoothPeer, central: CBCentral) {
        if peers[central.identifier] === peer { peers[central.identifier] = nil }
        if !peer.verified { refused[central.identifier] = Date().addingTimeInterval(60) }
        refused = refused.filter { $0.value > Date() }
    }

    fileprivate func run(_ work: @escaping () -> Void) { queue.async(execute: work) }
}

/// One Android device connected over Bluetooth.
final class BluetoothPeer: Peer {
    private let central: CBCentral
    private weak var server: BluetoothServer?
    private var buffer = Data()
    private var pending: [Data] = []
    private var closed = false

    override var overBluetooth: Bool { true }

    fileprivate init(central: CBCentral, server: BluetoothServer) {
        self.central = central
        self.server = server
    }

    /// Pieces of frames, in order. Whole frames are passed on as they complete.
    fileprivate func received(_ piece: Data) {
        guard !closed else { return }
        buffer.append(piece)
        while buffer.count >= 4 {
            let raw = buffer.prefix(4).reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
            // Pairing frames (the top bit) aren't accepted over Bluetooth, and nor is anything out of size.
            guard raw & 0x8000_0000 == 0, (29...(maxFrame + 64)).contains(Int(raw)) else { close(); return }
            let length = Int(raw)
            guard buffer.count >= 4 + length else { return }
            let frame = Data(buffer.dropFirst(4).prefix(length))
            buffer = Data(buffer.dropFirst(4 + length))
            onFrame?(self, frame, false)
        }
    }

    override func send(_ sealed: Data, plain: Bool = false) {
        guard !plain else { return }
        server?.run { [weak self] in
            guard let self, !self.closed else { return }
            var length = UInt32(sealed.count).bigEndian
            let frame = Data(bytes: &length, count: 4) + sealed
            let size = max(20, self.central.maximumUpdateValueLength)
            var offset = 0
            while offset < frame.count {
                self.pending.append(frame.subdata(in: offset..<min(offset + size, frame.count)))
                offset += size
            }
            self.flush()
        }
    }

    fileprivate func flush() {
        while let piece = pending.first {
            guard server?.push(piece, to: central) == true else { return }
            pending.removeFirst()
        }
    }

    /// A Mac can't hang up on a Bluetooth device, so a closed peer just stops listening and sending.
    override func close() {
        server?.run { [weak self] in
            guard let self, !self.closed else { return }
            self.closed = true
            self.pending.removeAll()
            self.server?.forget(self, central: self.central)
            self.onClose?(self)
        }
    }
}
