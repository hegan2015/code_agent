// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "CodeAgentApp",
    platforms: [.macOS(.v14)],
    targets: [
        .executableTarget(
            name: "CodeAgent",
            path: "Sources/CodeAgent"
        )
    ]
)
