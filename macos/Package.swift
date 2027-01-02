// swift-tools-version: 6.0
import Foundation
import PackageDescription

let packageDir = URL(fileURLWithPath: #filePath).deletingLastPathComponent().path
let rustLibDir = "\(packageDir)/Generated/lib"

let package = Package(
    name: "TNTmux",
    platforms: [
        .macOS(.v15),
    ],
    products: [
        .library(name: "TntmuxModel", targets: ["TntmuxModel"]),
        .library(name: "TntmuxWorkspace", targets: ["TntmuxWorkspace"]),
        .library(name: "TntmuxRenderer", targets: ["TntmuxRenderer"]),
        .executable(name: "TNTmux", targets: ["TntmuxApp"]),
    ],
    targets: [
        .target(
            name: "CTntmuxFFI",
            path: "Generated/CTntmuxFFI",
            publicHeadersPath: "include"
        ),
        .target(
            name: "TntmuxFFI",
            dependencies: ["CTntmuxFFI"],
            path: "Generated/TntmuxFFI",
            swiftSettings: [
                // UniFFI 0.33 generated Swift bindings emit Swift 5 concurrency constructs.
                .swiftLanguageMode(.v5),
            ],
            linkerSettings: [
                .unsafeFlags(["-L\(rustLibDir)", "-ltntmux_ffi"]),
                .linkedFramework("Security"),
                .linkedFramework("CoreFoundation"),
                .linkedFramework("SystemConfiguration"),
                .linkedLibrary("iconv"),
                .linkedLibrary("z"),
            ]
        ),
        .target(
            name: "TntmuxModel",
            dependencies: ["TntmuxFFI"]
        ),
        .target(
            name: "TntmuxWorkspace",
            dependencies: ["TntmuxFFI", "TntmuxModel"]
        ),
        .target(
            name: "TntmuxRenderer",
            dependencies: ["TntmuxFFI", "TntmuxModel"]
        ),
        .executableTarget(
            name: "TntmuxApp",
            dependencies: [
                "TntmuxFFI",
                "TntmuxModel",
                "TntmuxWorkspace",
                "TntmuxRenderer",
            ]
        ),
        .testTarget(
            name: "TntmuxFFITests",
            dependencies: ["TntmuxFFI"]
        ),
        .testTarget(
            name: "TntmuxModelTests",
            dependencies: ["TntmuxModel", "TntmuxFFI"]
        ),
        .testTarget(
            name: "TntmuxWorkspaceTests",
            dependencies: ["TntmuxWorkspace", "TntmuxModel", "TntmuxFFI"]
        ),
        .testTarget(
            name: "TntmuxRendererTests",
            dependencies: ["TntmuxRenderer", "TntmuxModel", "TntmuxFFI"]
        ),
        .testTarget(
            name: "TntmuxAppTests",
            dependencies: ["TntmuxApp", "TntmuxModel", "TntmuxWorkspace", "TntmuxRenderer", "TntmuxFFI"]
        ),
    ]
)
