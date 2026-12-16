// swift-tools-version: 6.0
// Host tests use the same framing, filtering and socket pump as the iOS app.
// The actual iOS target uses system CryptoKit and links gnirehtet via Xcode.
import PackageDescription
import Foundation

#if os(Linux)
let dependencies: [Package.Dependency] = [
    .package(url: "https://github.com/apple/swift-crypto.git", exact: "3.8.1")
]
let crypto: [Target.Dependency] = [.product(name: "Crypto", package: "swift-crypto")]
#else
let dependencies: [Package.Dependency] = []
let crypto: [Target.Dependency] = []
#endif

let package = Package(
    name: "WGNI",
    platforms: [.macOS(.v13)],
    dependencies: dependencies,
    targets: [
        .target(name: "WGNI", dependencies: crypto, path: "WGNI",
                exclude: ["AwareProvider.swift", "BLEProvider.swift", "WGNIApp.swift"],
                sources: ["Channels.swift", "Wire.swift", "RelaySession.swift"]),
        .testTarget(name: "WGNITests", dependencies: ["WGNI"], path: "Tests")
    ],
    swiftLanguageModes: [.v5]
)

// Opt-in debug harness. Never ship the loopback test endpoint or test code.
if ProcessInfo.processInfo.environment["WGNI_BUILD_HOST"] == "1" {
    let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
    package.targets.append(.systemLibrary(name: "CRelay", path: "Host/CRelay"))
    package.targets.append(.executableTarget(
        name: "WGNIHost", dependencies: ["WGNI", "CRelay"], path: "Host",
        exclude: ["CRelay"],
        linkerSettings: [
            .unsafeFlags([root.appendingPathComponent("Relay/build/libwgni_host.a").path]),
            .linkedFramework("Security", .when(platforms: [.macOS])),
            .linkedLibrary("iconv", .when(platforms: [.macOS]))
        ]))
}
