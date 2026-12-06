// Puts files on the clipboard and ends: dropclip <path>...
// DropRelay runs this rather than writing the clipboard itself. A file on DropRelay's own mount (see Sources/DropRelay/Dav.swift)
// put there by the app is not seen by Finder, but the same write from a separate plain program is. The file is written
// once as a plain file URL and then again as an item: that two-step write is the one that was shown to work.
import AppKit
let board = NSPasteboard.general
let urls = CommandLine.arguments.dropFirst().map { URL(fileURLWithPath: $0) }
board.clearContents()
_ = board.writeObjects(urls as [NSURL])
_ = board.types
board.clearContents()
let items = urls.map { url -> NSPasteboardItem in
    let item = NSPasteboardItem()
    item.setString(url.absoluteString, forType: .fileURL)
    return item
}
exit(board.writeObjects(items) ? 0 : 1)
