// Signs a release zip for the Mac app's updater: swift sign-update.swift <zip>
// Makes the signing key the first time, in ~/.config/droprelay/update.key, and prints the public key the app
// checks against. Keep that key file safe: without it, installed copies can't be sent updates.
import CryptoKit
import Foundation

let keyURL = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".config/droprelay/update.key")
let key: Curve25519.Signing.PrivateKey
if let data = try? Data(contentsOf: keyURL), let saved = try? Curve25519.Signing.PrivateKey(rawRepresentation: data) {
    key = saved
} else {
    key = Curve25519.Signing.PrivateKey()
    try FileManager.default.createDirectory(at: keyURL.deletingLastPathComponent(), withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
    FileManager.default.createFile(atPath: keyURL.path, contents: key.rawRepresentation, attributes: [.posixPermissions: 0o600])
    FileHandle.standardError.write("Made a new signing key at \(keyURL.path)\n".data(using: .utf8)!)
}
let args = CommandLine.arguments.dropFirst()
if args.first == "--public" {
    print(key.publicKey.rawRepresentation.base64EncodedString())
    exit(0)
}
guard let zip = args.first else { FileHandle.standardError.write("usage: sign-update.swift <zip> | --public\n".data(using: .utf8)!); exit(2) }
let signature = try key.signature(for: Data(contentsOf: URL(fileURLWithPath: zip)))
try signature.base64EncodedString().write(toFile: zip + ".sig", atomically: true, encoding: .utf8)
print("Signed \(zip)")
