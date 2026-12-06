import AppKit
import CryptoKit
import Foundation

/// Keeps the app up to date from the project's GitHub releases.
///
/// Every few hours it looks for a newer release. A Mac zip is only installed if it carries a signature made with the
/// project's own key, checked against the public key below, so a changed or swapped download is never opened. With
/// automatic updates on, it then swaps itself for the new copy and restarts, which takes about a second. Main thread only.
final class Updater: ObservableObject {
    static let shared = Updater()

    enum Phase: Equatable {
        case idle
        case checking
        case upToDate
        case downloading(String)
        /// Downloaded and checked, waiting for a restart.
        case ready(String)
        case failed(String)
    }

    @Published private(set) var phase: Phase = .idle
    @Published var automatic = UserDefaults.standard.object(forKey: "autoUpdate") as? Bool ?? true {
        didSet {
            UserDefaults.standard.set(automatic, forKey: "autoUpdate")
            if automatic, case .ready = phase { install() }
        }
    }

    /// Betas are the project's pre-releases. On by default when this copy is itself a test build.
    @Published var includeBetas = UserDefaults.standard.object(forKey: "updateBetas") as? Bool
        ?? (Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "").contains("-") {
        didSet {
            UserDefaults.standard.set(includeBetas, forKey: "updateBetas")
            if case .ready = phase { return }
            check()
        }
    }

    /// The public half of the key releases are signed with (Tools/sign-update.swift).
    private static let publicKey = "dPzV5GcrutnhV3B2G7WtmaF80AQMldqpNkV9Anpyv8Y="
    private static let feed = URL(string: "https://api.github.com/repos/DrRetroMod/DropRelay/releases?per_page=10")!

    let current = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0"
    private var timer: Timer?
    private var downloaded: URL?
    private var quiet = false

    private init() {}

    func start() {
        guard timer == nil else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 20) { self.check(quietly: true) }
        timer = Timer.scheduledTimer(withTimeInterval: 6 * 3600, repeats: true) { [weak self] _ in self?.check(quietly: true) }
        timer?.tolerance = 600
    }

    /// Quietly: a failed check while offline isn't worth showing.
    func check(quietly: Bool = false) {
        switch phase {
        case .checking, .downloading: return
        case .ready: if automatic { install() }; return
        default: break
        }
        phase = .checking
        quiet = quietly
        var request = URLRequest(url: UserDefaults.standard.string(forKey: "updateFeed").flatMap(URL.init(string:)) ?? Self.feed)
        // Always fresh: a cached list from before a release would hide it.
        request.cachePolicy = .reloadIgnoringLocalCacheData
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        request.setValue("DropRelay-Updater", forHTTPHeaderField: "User-Agent")
        request.timeoutInterval = 30
        URLSession.shared.dataTask(with: request) { data, _, error in
            DispatchQueue.main.async {
                guard let data, error == nil, let releases = try? JSONDecoder().decode([Release].self, from: data) else {
                    self.phase = quietly ? .idle : .failed("Couldn't check for updates.")
                    return
                }
                self.consider(releases)
            }
        }.resume()
    }

    private struct Release: Decodable {
        struct Asset: Decodable { let name: String; let browser_download_url: URL }
        let tag_name: String
        let draft: Bool
        let prerelease: Bool
        let assets: [Asset]
    }

    private func consider(_ releases: [Release]) {
        let newest = releases
            .filter { !$0.draft && (includeBetas || !$0.prerelease) && $0.assets.contains { $0.name.hasSuffix("-mac.zip") } }
            .max { Self.isNewer($1.tag_name, than: $0.tag_name) }
        guard let release = newest, Self.isNewer(release.tag_name, than: current),
              let zip = release.assets.first(where: { $0.name.hasSuffix("-mac.zip") }),
              let sig = release.assets.first(where: { $0.name == zip.name + ".sig" }) else {
            phase = quiet ? .idle : .upToDate
            if !quiet { DispatchQueue.main.asyncAfter(deadline: .now() + 8) { if self.phase == .upToDate { self.phase = .idle } } }
            return
        }
        let version = Self.trimmed(release.tag_name)
        phase = .downloading(version)
        download(zip.browser_download_url, sig.browser_download_url, version)
    }

    private func download(_ zipURL: URL, _ sigURL: URL, _ version: String) {
        fetch(sigURL) { sigData in
            self.fetch(zipURL) { zipData in
                DispatchQueue.global(qos: .utility).async {
                    let result = Self.unpack(zipData, signature: sigData, version: version)
                    DispatchQueue.main.async {
                        switch result {
                        case .success(let app):
                            self.downloaded = app
                            self.phase = .ready(version)
                            if self.automatic { self.install() }
                        case .failure(let problem):
                            self.phase = .failed(problem.text)
                        }
                    }
                }
            }
        }
    }

    private func fetch(_ url: URL, then: @escaping (Data) -> Void) {
        var request = URLRequest(url: url)
        request.setValue("DropRelay-Updater", forHTTPHeaderField: "User-Agent")
        request.timeoutInterval = 120
        URLSession.shared.dataTask(with: request) { data, response, error in
            guard let data, error == nil, (response as? HTTPURLResponse)?.statusCode ?? 200 < 300 else {
                DispatchQueue.main.async { self.phase = .failed("Couldn't download the update.") }
                return
            }
            then(data)
        }.resume()
    }

    private struct Problem: Error { let text: String }

    /// Checks the signature before anything is opened, then unzips and checks the app inside.
    private static func unpack(_ zip: Data, signature: Data, version: String) -> Result<URL, Problem> {
        guard let key = try? Curve25519.Signing.PublicKey(rawRepresentation: Data(base64Encoded: publicKey)!),
              let sig = Data(base64Encoded: String(decoding: signature, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)),
              key.isValidSignature(sig, for: zip) else {
            return .failure(Problem(text: "The update's signature didn't match, so it wasn't installed."))
        }
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("DropRelay-update-\(UUID().uuidString)")
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            let file = folder.appendingPathComponent("update.zip")
            try zip.write(to: file)
            let ditto = Process()
            ditto.executableURL = URL(fileURLWithPath: "/usr/bin/ditto")
            ditto.arguments = ["-x", "-k", file.path, folder.path]
            try ditto.run()
            ditto.waitUntilExit()
            guard ditto.terminationStatus == 0 else { throw Problem(text: "Couldn't unzip the update.") }
            let app = folder.appendingPathComponent("DropRelay.app")
            let info = Bundle(url: app)?.infoDictionary
            guard info?["CFBundleIdentifier"] as? String == Bundle.main.bundleIdentifier,
                  info?["CFBundleShortVersionString"] as? String == version else {
                throw Problem(text: "The update wasn't the app it should have been.")
            }
            return .success(app)
        } catch let problem as Problem {
            return .failure(problem)
        } catch {
            return .failure(Problem(text: "Couldn't unpack the update."))
        }
    }

    /// Swaps this copy of the app for the new one, then restarts it.
    func install() {
        guard case .ready = phase, let new = downloaded else { return }
        let here = Bundle.main.bundleURL
        guard here.pathExtension == "app", FileManager.default.isWritableFile(atPath: here.deletingLastPathComponent().path) else {
            phase = .failed("Move DropRelay to your Applications folder so it can update itself.")
            return
        }
        do {
            // The running copy keeps working from memory until it quits.
            _ = try FileManager.default.replaceItemAt(here, withItemAt: new, options: .usingNewMetadataOnly)
        } catch {
            phase = .failed("Couldn't replace the app: \(error.localizedDescription)")
            return
        }
        // A small shell left behind opens the new copy once this one has quit. Opening it from here and waiting to be
        // told it started didn't work: the new copy waits for this one to quit first, so each waited for the other and
        // this copy was left running.
        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/bin/sh")
        helper.arguments = [
            "-c", "while kill -0 \"$1\" 2>/dev/null; do sleep 0.2; done; /usr/bin/open -n -g \"$2\" --args \"$3\"",
            "droprelay-restart", String(ProcessInfo.processInfo.processIdentifier), here.path, Updater.afterUpdate,
        ]
        do {
            try helper.run()
        } catch {
            phase = .failed("Updated, but couldn't restart: \(error.localizedDescription). Quit and open DropRelay again.")
            return
        }
        NSApp.terminate(nil)
    }

    static let afterUpdate = "--after-update"

    /// At launch: if another copy is running, this one waits for it to quit when it's the copy an update just
    /// opened, and otherwise leaves, since one DropRelay is enough.
    static func settleOtherCopies() {
        let me = ProcessInfo.processInfo.processIdentifier
        func others() -> [NSRunningApplication] {
            NSRunningApplication.runningApplications(withBundleIdentifier: Bundle.main.bundleIdentifier ?? "app.droprelay.mac")
                .filter { $0.processIdentifier != me && !$0.isTerminated }
        }
        guard !others().isEmpty else { return }
        if CommandLine.arguments.contains(afterUpdate) {
            let deadline = Date().addingTimeInterval(15)
            while !others().isEmpty, Date() < deadline { Thread.sleep(forTimeInterval: 0.1) }
        } else {
            others().first?.activate()
            exit(0)
        }
    }

    /// "v0.1.10-alpha" is newer than "0.1.9-alpha". The numbers decide; the suffix doesn't.
    static func isNewer(_ a: String, than b: String) -> Bool {
        let x = numbers(a), y = numbers(b)
        for i in 0..<max(x.count, y.count) {
            let p = i < x.count ? x[i] : 0, q = i < y.count ? y[i] : 0
            if p != q { return p > q }
        }
        return false
    }

    private static func numbers(_ version: String) -> [Int] {
        trimmed(version).split(separator: "-").first.map { $0.split(separator: ".").map { Int($0) ?? 0 } } ?? []
    }

    private static func trimmed(_ tag: String) -> String { tag.hasPrefix("v") ? String(tag.dropFirst()) : tag }
}
