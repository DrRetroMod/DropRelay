import Foundation

/// One thing that was copied, on any device.
struct Clip: Identifiable, Equatable {
    let id = UUID()
    let text: String
    /// Where it was copied: this Mac's name, "iPhone or iPad", or the Android device's name.
    let device: String
    /// Copied on an Apple device (this Mac, or an iPhone or iPad through Universal Clipboard).
    let fromApple: Bool
    var at = Date()
}

/// What goes over the wire, inside the encryption. The same shape is used by the Android app.
///
/// - `hello`: sent first by each side. The device's `name`, and `nonce`, which the Mac sends back so the device
///   knows the reply is fresh and comes from something holding the key.
/// - `clip`: something copied. `id` is unique, so it is never applied twice; `ts` is when it was sent.
/// - `offer`, `retract`, `want`, `chunk`, `ack`, `deny`, `cancel`: moving files (see Files.swift).
/// - `ping`: keeps the connection open through routers that drop idle ones.
struct Wire: Codable {
    var t: String
    var id: String?
    var name: String?
    var text: String?
    var nonce: String?
    /// Pairing only: a public key, and the sync key sealed for the device.
    var pub: String?
    var box: String?
    /// Files, folders and images. `offer` lists them (`items`, and `push` if the sender wants them received at once
    /// rather than on paste); `want` asks for one `item`; `chunk` carries `data` (base64), numbered by `seq`, `last`
    /// on the final one; `ack` lets the sender continue; `deny`/`cancel` end it, with `err` saying why; `retract`
    /// withdraws an offer.
    var items: [WireItem]?
    var item: String?
    var seq: Int?
    var data: String?
    var last: Bool?
    var err: String?
    /// On the last chunk: SHA-256 of everything sent, so the receiver can tell a damaged copy.
    var sum: String?
    var push: Bool?
    var ts: Double = Date().timeIntervalSince1970 * 1000

    /// Messages older or newer than this are refused, so a recorded one can't be played back later.
    static let window: Double = 120_000

    var fresh: Bool { abs(Date().timeIntervalSince1970 * 1000 - ts) < Wire.window }
}

/// The Bonjour type both apps use to find each other.
let serviceType = "_droprelay._tcp"
let defaultPort: UInt16 = 47310
/// Larger than any sensible piece of copied text, and small enough that nobody can make us hold gigabytes.
let maxFrame = 1_000_000
