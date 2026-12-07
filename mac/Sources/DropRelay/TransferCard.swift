import AppKit
import SwiftUI

/// A small card at the top right of the screen while files go to or come from a device: how far it's got, with Hide
/// and Cancel, then Sent or Received (or why not) for a moment. Every transfer shows it, whichever way it goes.
/// Files and Relay tell it what's happening; any thread may.
final class TransferCard: ObservableObject {
    static let shared = TransferCard()

    enum Step: Equatable { case going, done, failed(String) }

    struct Job {
        let id: String
        let incoming: Bool
        let title: String
        let device: String
        var sizes: [String: Int64]
        var bytes: [String: Int64] = [:]
        var finished = Set<String>()
        var step = Step.going
        var total: Int64 { sizes.values.reduce(0) { $0 + max($1, 0) } }
        var moved: Int64 { bytes.values.reduce(0, +) }
    }

    @Published private(set) var job: Job?
    private var hidden = false
    private var lastShown = Date.distantPast
    /// Cancel was clicked: stop this transfer. Set by Relay.
    var onCancel: ((Job) -> Void)?

    // MARK: Told by Files and Relay

    /// Files are about to go to [device] (or come from it, when [incoming]). Ignored while another transfer shows.
    func start(_ batch: String, items: [WireItem], device: String, incoming: Bool) {
        DispatchQueue.main.async { [self] in
            if let job, job.id == batch || job.step == .going { return }
            let title = items.count == 1 ? items[0].name : "\(items.count) items"
            job = Job(id: batch, incoming: incoming, title: title, device: device,
                      sizes: Dictionary(items.map { ($0.id, $0.size) }, uniquingKeysWith: { a, _ in a }))
            hidden = false
            show()
        }
    }

    /// [bytes] of [item] have arrived (or been confirmed by the device, when sending).
    func progress(_ batch: String, item: String, bytes: Int64) {
        DispatchQueue.main.async { [self] in
            guard var job, job.id == batch, job.step == .going else { return }
            job.bytes[item] = bytes
            self.job = job
        }
    }

    func itemDone(_ batch: String, item: String) {
        DispatchQueue.main.async { [self] in
            guard var job, job.id == batch, job.step == .going else { return }
            job.finished.insert(item)
            job.bytes[item] = job.sizes[item] ?? job.bytes[item] ?? 0
            if job.finished.isSuperset(of: job.sizes.keys) {
                job.step = .done
                self.job = job
                show()
                end(after: 2.5)
            } else { self.job = job }
        }
    }

    func failed(_ batch: String, why: String) {
        DispatchQueue.main.async { [self] in
            guard var job, job.id == batch, job.step == .going else { return }
            job.step = .failed(why)
            self.job = job
            show()
            end(after: 4)
        }
    }

    // MARK: The buttons

    func cancel() {
        guard let job else { return }
        if job.step != .going { return close() }
        onCancel?(job)
        failed(job.id, why: "Cancelled")
    }

    func hide() { hidden = true; CardWindow.hide() }

    func close() { job = nil; CardWindow.hide() }

    private func end(after seconds: Double) {
        let id = job?.id
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds) { [self] in
            if let job, job.id == id, job.step != .going { close() }
        }
    }

    private func show() {
        lastShown = Date()
        if !hidden { CardWindow.show() }
    }
}

/// The card's own window: floats over other apps on every Space, without taking focus from them.
private enum CardWindow {
    static var panel: NSPanel?

    static func show() {
        if panel == nil {
            let host = NSHostingView(rootView: CardView().environmentObject(TransferCard.shared))
            let panel = NSPanel(contentRect: NSRect(x: 0, y: 0, width: 340, height: 120),
                                styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: false)
            panel.contentView = host
            panel.isOpaque = false
            panel.backgroundColor = .clear
            panel.hasShadow = true
            panel.level = .floating
            panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
            panel.isReleasedWhenClosed = false
            panel.hidesOnDeactivate = false
            self.panel = panel
        }
        guard let panel, let screen = NSScreen.main else { return }
        panel.setContentSize(CardView.size)
        let frame = screen.visibleFrame
        panel.setFrameOrigin(NSPoint(x: frame.maxX - panel.frame.width - 16, y: frame.maxY - panel.frame.height - 12))
        panel.orderFrontRegardless()
    }

    static func hide() { panel?.orderOut(nil) }
}

private struct CardView: View {
    /// Fixed, so the window needn't wait for SwiftUI to measure it.
    static let size = NSSize(width: 340, height: 110)
    @EnvironmentObject var card: TransferCard
    @ObservedObject private var look = Look.shared

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if let job = card.job {
                Text(title(job)).font(.system(size: 13, weight: .semibold)).lineLimit(1).truncationMode(.middle)
                Text(detail(job)).font(.system(size: 11)).foregroundStyle(Theme.muted).lineLimit(2)
                Bar(fraction: fraction(job), busy: job.step == .going && fraction(job) == nil)
                    .opacity(job.step == .going || job.step == .done ? 1 : 0)
                HStack(spacing: 18) {
                    Spacer()
                    if job.step == .going {
                        Button("Hide") { card.hide() }
                        Button("Cancel") { card.cancel() }
                    } else {
                        Button("Close") { card.close() }
                    }
                }
                .buttonStyle(.plain)
                .foregroundStyle(Theme.apple)
                .font(.system(size: 12, weight: .semibold))
            }
        }
        .padding(14)
        .frame(width: CardView.size.width, height: CardView.size.height, alignment: .topLeading)
        .background(RoundedRectangle(cornerRadius: 14).fill(Theme.panel))
        .foregroundStyle(Theme.ink)
        .preferredColorScheme(.dark)
        .id(look.palette)
    }

    /// The bar: how far it's got, or a sliding piece while the size isn't known yet (a folder being zipped).
    private struct Bar: View {
        let fraction: Double?
        let busy: Bool

        var body: some View {
            GeometryReader { box in
                ZStack(alignment: .leading) {
                    Capsule().fill(Theme.ink.opacity(0.12))
                    if let fraction {
                        Capsule().fill(Theme.apple).frame(width: max(4, box.size.width * fraction))
                    } else if busy {
                        TimelineView(.animation) { time in
                            let t = time.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1.4) / 1.4
                            Capsule().fill(Theme.apple).frame(width: box.size.width * 0.3)
                                .offset(x: (box.size.width * 1.3) * t - box.size.width * 0.3)
                        }
                        .clipShape(Capsule())
                    }
                }
            }
            .frame(height: 5)
        }
    }

    private func title(_ job: TransferCard.Job) -> String {
        switch job.step {
        case .going: return (job.incoming ? "Receiving " : "Sending ") + job.title
        case .done: return job.incoming ? "Received \(job.title)" : "Sent \(job.title) to \(job.device)"
        case .failed: return (job.incoming ? "Didn't receive " : "Didn't send ") + job.title
        }
    }

    private func detail(_ job: TransferCard.Job) -> String {
        switch job.step {
        case .failed(let why): return why
        case .done: return job.total > 0 ? sizeText(job.total) : "Done"
        case .going:
            let way = job.incoming ? "From \(job.device)" : "To \(job.device)"
            guard job.total > 0 else { return "\(way) · \(sizeText(job.moved))" }
            let percent = Int(min(100, job.moved * 100 / job.total))
            return "\(way) · \(sizeText(job.moved)) of \(sizeText(job.total)) · \(percent)%"
        }
    }

    private func fraction(_ job: TransferCard.Job) -> Double? {
        if job.step == .done { return 1 }
        guard job.step == .going, job.total > 0 else { return nil }
        return min(1, Double(job.moved) / Double(job.total))
    }
}
