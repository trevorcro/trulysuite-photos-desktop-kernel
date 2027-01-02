// swift-tools-version: 5.9
// truly_panorama on the iPhone (2026-12-16): CoreMotion's device motion for
// panoramas (TrulyPanoramaPlugin). The same code as ../truly_panorama.podspec.
import PackageDescription

let package = Package(
    name: "truly_panorama",
    platforms: [
        .iOS("13.0")
    ],
    products: [
        .library(name: "truly-panorama", targets: ["truly_panorama"])
    ],
    dependencies: [],
    targets: [
        .target(
            name: "truly_panorama",
            dependencies: [],
            linkerSettings: [
                .linkedFramework("CoreMotion")
            ]
        )
    ]
)
