// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "DropRelay",
    platforms: [.macOS(.v14)],
    targets: [
        .executableTarget(name: "DropRelay", path: "Sources/DropRelay"),
    ]
)
