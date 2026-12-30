// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "CapgoCapacitorDownloader",
    platforms: [.iOS(.v16)],
    products: [
        .library(
            name: "CapgoCapacitorDownloader",
            targets: ["CapacitorDownloaderPlugin"])
    ],
    dependencies: [
        .package(url: "https://github.com/ionic-team/capacitor.git", from: "9.0.0")
    ],
    targets: [
        .target(
            name: "CapacitorDownloaderBootstrap",
            path: "ios/Sources/CapacitorDownloaderBootstrap",
            publicHeadersPath: "include"),
        .target(
            name: "CapacitorDownloaderPlugin",
            dependencies: [
                "CapacitorDownloaderBootstrap",
                .product(name: "Capacitor", package: "capacitor")
            ],
            path: "ios/Sources/CapacitorDownloaderPlugin",
            linkerSettings: [
                .linkedFramework("BackgroundTasks")
            ]),
        .testTarget(
            name: "CapacitorDownloaderPluginTests",
            dependencies: [
                "CapacitorDownloaderPlugin",
                .product(name: "Capacitor", package: "capacitor"),
            ],
            path: "ios/Tests/CapacitorDownloaderPluginTests")
    ]
)
