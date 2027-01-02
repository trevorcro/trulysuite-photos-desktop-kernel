// Which build of each of our apps this iPhone has (the user, 2026-12-31:
// "yes, add the shared build number"). An iPhone tells no app another's
// version, so each of ours writes its own build number as it starts, and A
// Truly Suite Launcher reads them (Dart: InstalledBuilds).
//
// Kept in a keychain group of its own, <team>.com.trulysuite.builds, never
// the one with the sign-in: apps without an account have no business there.
// Each app names it in ios/Runner/Runner.entitlements, AFTER its own group:
// what an app saves without naming a group goes to the first. An app that does
// not name it is refused by the keychain, and is only not told of.
import Flutter
import Foundation
import Security

public class TrulyUiPlugin: NSObject, FlutterPlugin {
  private static let service = "com.trulysuite.builds"
  private static let queue = DispatchQueue(label: "com.trulysuite.builds")

  public static func register(with registrar: FlutterPluginRegistrar) {
    let channel = FlutterMethodChannel(name: "trulysuite/ui",
                                       binaryMessenger: registrar.messenger())
    registrar.addMethodCallDelegate(TrulyUiPlugin(), channel: channel)
    queue.async { writeOwn() }
  }

  public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    guard call.method == "installedBuilds" else {
      result(FlutterMethodNotImplemented)
      return
    }
    TrulyUiPlugin.queue.async {
      let builds = TrulyUiPlugin.readAll()
      DispatchQueue.main.async { result(builds) }
    }
  }

  /// "<team>.com.trulysuite.builds". The keychain says the team: the group it
  /// gives an item saved without one begins with it.
  private static let group: String? = {
    let probe: [String: Any] = [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: "com.trulysuite.team",
      kSecAttrAccount as String: "team",
    ]
    var asked = probe
    asked[kSecReturnAttributes as String] = true
    var found: CFTypeRef?
    var status = SecItemCopyMatching(asked as CFDictionary, &found)
    if status == errSecItemNotFound {
      asked[kSecAttrAccessible as String] =
        kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
      status = SecItemAdd(asked as CFDictionary, &found)
    }
    guard status == errSecSuccess,
          let own = (found as? [String: Any])?[kSecAttrAccessGroup as String] as? String,
          let team = own.split(separator: ".").first
    else { return nil }
    return "\(team).\(service)"
  }()

  private static func item(_ group: String) -> [String: Any] {
    [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccessGroup as String: group,
    ]
  }

  private static func writeOwn() {
    guard let group = group,
          let app = Bundle.main.bundleIdentifier,
          let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String
    else { return }
    var own = item(group)
    own[kSecAttrAccount as String] = app
    // This iPhone's only: a new one set up from its backup has other copies.
    let value: [String: Any] = [
      kSecValueData as String: Data(build.utf8),
      kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
    ]
    var status = SecItemUpdate(own as CFDictionary, value as CFDictionary)
    if status == errSecItemNotFound {
      status = SecItemAdd(own.merging(value) { $1 } as CFDictionary, nil)
    }
    if status != errSecSuccess {
      NSLog("truly_ui: build number not shared (%d)", status)
    }
  }

  /// By app id. One removed from the iPhone is still in it: the keychain
  /// outlives an app.
  private static func readAll() -> [String: Int] {
    guard let group = group else { return [:] }
    var asked = item(group)
    asked[kSecMatchLimit as String] = kSecMatchLimitAll
    asked[kSecReturnAttributes as String] = true
    asked[kSecReturnData as String] = true
    var found: CFTypeRef?
    guard SecItemCopyMatching(asked as CFDictionary, &found) == errSecSuccess,
          let items = found as? [[String: Any]]
    else { return [:] }
    var builds: [String: Int] = [:]
    for one in items {
      if let app = one[kSecAttrAccount as String] as? String,
         let data = one[kSecValueData as String] as? Data,
         let build = Int(String(decoding: data, as: UTF8.self)) {
        builds[app] = build
      }
    }
    return builds
  }
}
