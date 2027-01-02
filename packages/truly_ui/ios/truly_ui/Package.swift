// swift-tools-version: 5.9
// truly_ui on the iPhone (2026-12-31): each app's build number, shared with
// A Truly Suite Launcher (TrulyUiPlugin).
import PackageDescription

let package = Package(
    name: "truly_ui",
    platforms: [
        .iOS("15.0"),
    ],
    products: [
        .library(name: "truly-ui", targets: ["truly_ui"])
    ],
    dependencies: [],
    targets: [
        .target(
            name: "truly_ui",
            dependencies: [],
            resources: [
                .process("PrivacyInfo.xcprivacy")
            ]
        )
    ]
)
