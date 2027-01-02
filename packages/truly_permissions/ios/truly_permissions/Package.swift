// swift-tools-version: 5.9
// truly_permissions on the iPhone (2026-12-21): checks and asks for camera,
// microphone, photos, contacts, location and notifications
// (TrulyPermissionsPlugin). The same code as ../truly_permissions.podspec.
import PackageDescription

let package = Package(
    name: "truly_permissions",
    platforms: [
        .iOS("13.0")
    ],
    products: [
        .library(name: "truly-permissions", targets: ["truly_permissions"])
    ],
    dependencies: [],
    targets: [
        .target(
            name: "truly_permissions",
            dependencies: [],
            linkerSettings: [
                .linkedFramework("AVFoundation"),
                .linkedFramework("Photos"),
                .linkedFramework("Contacts"),
                .linkedFramework("CoreLocation"),
                .linkedFramework("UserNotifications")
            ]
        )
    ]
)
