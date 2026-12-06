import CryptoKit
import Foundation

/// The keys: one for each paired device, so any one can be unpaired, and a one-time key for the QR code.
///
/// Messages are sealed with AES-256-GCM: each has a fresh random nonce, and anything changed on the way fails to
/// open. Keys are kept in files only this user can read. Not the Keychain, because an app signed on this Mac
/// alone (not by a developer account) would ask for the Keychain password after every rebuild. Main thread only.
final class Keyring {
    struct Device: Codable, Identifiable, Equatable {
        let id: UUID
        var name: String
        let key: Data
        let paired: Date
        /// A favourite: files it sends (Send, Share) are saved without asking, in `folder`.
        var auto: Bool?
        var folder: String?
    }

    private(set) var devices: [Device] = []
    /// In the QR code. A device that connects with it is given a key of its own, and this one is replaced.
    /// Devices paired with the first alpha, when every device shared one key, use it too until they're moved over.
    private(set) var pending: Data
    private let folder: URL

    init() {
        folder = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("DropRelay", isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        if let data = try? Data(contentsOf: folder.appendingPathComponent("pairing.key")), data.count == 32 {
            pending = data
        } else {
            pending = Keyring.newKey()
        }
        if let data = try? Data(contentsOf: folder.appendingPathComponent("devices.json")),
           let saved = try? JSONDecoder().decode([Device].self, from: data) {
            devices = saved
        }
        save()
    }

    private static func newKey() -> Data { SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) } }

    private func save() {
        let write = { (name: String, data: Data) in
            FileManager.default.createFile(atPath: self.folder.appendingPathComponent(name).path, contents: data, attributes: [.posixPermissions: 0o600])
        }
        write("pairing.key", pending)
        if let data = try? JSONEncoder().encode(devices) { write("devices.json", data) }
    }

    /// For the QR code: base64url, no padding.
    var pendingText: String { Keyring.text(pending) }

    static func text(_ key: Data) -> String {
        key.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    /// A new device, with a key of its own.
    func add(name: String) -> Device {
        let device = Device(id: UUID(), name: name, key: Keyring.newKey(), paired: Date())
        devices.append(device)
        save()
        return device
    }

    func rename(_ id: UUID, to name: String) {
        guard let i = devices.firstIndex(where: { $0.id == id }), devices[i].name != name else { return }
        devices[i].name = name
        save()
    }

    func setAuto(_ id: UUID, on: Bool? = nil, folder: String? = nil) {
        guard let i = devices.firstIndex(where: { $0.id == id }) else { return }
        if let on { devices[i].auto = on }
        if let folder { devices[i].folder = folder }
        save()
    }

    func remove(_ id: UUID) {
        devices.removeAll { $0.id == id }
        save()
    }

    /// After the QR code's key has been used, so a photo of the old code is no use.
    func replacePending() {
        pending = Keyring.newKey()
        save()
    }

    /// Forgets every device, and makes a new QR code.
    func reset() {
        devices.removeAll()
        replacePending()
    }

    /// Which key a device's first message was sealed with: one of a paired device's, or the QR code's (nil device).
    func identify(_ sealed: Data) -> (device: Device?, key: Data, plain: Data)? {
        for device in devices {
            if let plain = open(sealed, with: device.key) { return (device, device.key, plain) }
        }
        if let plain = open(sealed, with: pending) { return (nil, pending, plain) }
        return nil
    }

    /// Nonce (12 bytes), then the ciphertext, then the tag (16 bytes).
    func seal(_ plain: Data, with key: Data) -> Data? {
        try? AES.GCM.seal(plain, using: SymmetricKey(data: key)).combined
    }

    func open(_ sealed: Data, with key: Data) -> Data? {
        guard let box = try? AES.GCM.SealedBox(combined: sealed) else { return nil }
        return try? AES.GCM.open(box, using: SymmetricKey(data: key))
    }
}
