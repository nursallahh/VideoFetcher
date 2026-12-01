// swift-tools-version:5.9
// VideoFetcher çekirdeği: platformdan bağımsız (iOS, macOS, Windows, Linux) Swift paketi.
// Android `:core` modülünün (Kotlin) Swift portu. Windows'ta `swift test` ile test edilebilir.
import PackageDescription

let package = Package(
    name: "VideoFetcherCore",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [
        .library(name: "VideoFetcherCore", targets: ["VideoFetcherCore"]),
    ],
    targets: [
        .target(
            name: "VideoFetcherCore",
            path: "Sources/VideoFetcherCore"
        ),
        .testTarget(
            name: "VideoFetcherCoreTests",
            dependencies: ["VideoFetcherCore"],
            path: "Tests/VideoFetcherCoreTests"
        ),
    ],
    swiftLanguageVersions: [.v5]
)
