// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "TetherCore",
    platforms: [.macOS(.v13)],
    targets: [
        .target(
            name: "TetherCore",
            path: "Tether",
            exclude: ["Browser.swift", "Info.plist", "Sharing.swift", "TetherApp.swift"],
            sources: ["Relay.swift"]
        ),
        .testTarget(name: "TetherCoreTests", dependencies: ["TetherCore"], path: "TetherTests")
    ]
)
