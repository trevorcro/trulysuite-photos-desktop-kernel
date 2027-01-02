// What a Truly app is allowed on the iPhone, and asking for it (2026-12-21,
// the user: a refused camera left the Camera app spinning for ever, "we
// need a better way to ask user for permissions if they already declined").
// iOS shows its own prompt ONCE per kind; after "Don't Allow" only the
// Settings app turns it back on, so `check` tells refused (denied) from
// never asked (undetermined), and Dart's TrulyPermissions.ensure sends the
// person to Settings for the first and asks for the second.
//
// trulysuite/permissions (the same channel as Android's plugin):
//   check {kinds}  -> {kind: {applies, granted, partial, denied,
//                     undetermined}}: applies false for a kind iOS has no
//                     prompt for here, or whose usage string the app's
//                     Info.plist lacks (asking without one crashes the app)
//   ask {kind}     -> true when allowed after; the system prompt is shown
//                     only while undetermined, else the answer as it is
//   appSettings    -> the Settings app's page for this app opened
//   appName        -> CFBundleDisplayName, else CFBundleName
// No Info.plist keys of its own: each app declares its usage strings.
import AVFoundation
import Contacts
import CoreLocation
import Flutter
import Photos
import UIKit
import UserNotifications

public class TrulyPermissionsPlugin: NSObject, FlutterPlugin, CLLocationManagerDelegate {
    private var locationManager: CLLocationManager?
    private var locationAnswers: [(Bool) -> Void] = []

    public static func register(with registrar: FlutterPluginRegistrar) {
        let instance = TrulyPermissionsPlugin()
        let channel = FlutterMethodChannel(
            name: "trulysuite/permissions",
            binaryMessenger: registrar.messenger())
        registrar.addMethodCallDelegate(instance, channel: channel)
    }

    public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        let args = call.arguments as? [String: Any] ?? [:]
        switch call.method {
        case "check":
            let kinds = args["kinds"] as? [String] ?? []
            checkAll(kinds) { states in result(states) }
        case "ask":
            let kind = args["kind"] as? String ?? ""
            ask(kind) { granted in result(granted) }
        case "appSettings":
            guard let url = URL(string: UIApplication.openSettingsURLString) else {
                result(false)
                return
            }
            UIApplication.shared.open(url, options: [:]) { ok in result(ok) }
        case "appName":
            let info = Bundle.main.infoDictionary ?? [:]
            result((info["CFBundleDisplayName"] as? String) ?? (info["CFBundleName"] as? String))
        case "bluetoothAudio":
            result(false)
        default:
            result(FlutterMethodNotImplemented)
        }
    }

    // ------------------------------------------------------------- state

    private enum Status {
        case none, granted, partial, denied, undetermined

        var map: [String: Bool] {
            [
                "applies": self != .none,
                "granted": self == .granted,
                "partial": self == .partial,
                "denied": self == .denied,
                "undetermined": self == .undetermined,
            ]
        }
    }

    /// The Info.plist usage string a kind's prompt needs (nil: none needed).
    private static let usageKey: [String: String] = [
        "camera": "NSCameraUsageDescription",
        "microphone": "NSMicrophoneUsageDescription",
        "photos": "NSPhotoLibraryUsageDescription",
        "contacts": "NSContactsUsageDescription",
        "location": "NSLocationWhenInUseUsageDescription",
    ]

    private static let kinds: Set<String> = [
        "camera", "microphone", "photos", "contacts", "location", "notifications",
    ]

    /// Whether this app may be asked for [kind] at all.
    private func applies(_ kind: String) -> Bool {
        guard Self.kinds.contains(kind) else { return false }
        guard let key = Self.usageKey[kind] else { return true }
        let words = Bundle.main.object(forInfoDictionaryKey: key) as? String
        return !(words ?? "").isEmpty
    }

    private func checkAll(_ kinds: [String], done: @escaping ([String: [String: Bool]]) -> Void) {
        var states: [String: [String: Bool]] = [:]
        let group = DispatchGroup()
        let lock = NSLock()
        for kind in kinds {
            group.enter()
            status(kind) { s in
                lock.lock()
                states[kind] = s.map
                lock.unlock()
                group.leave()
            }
        }
        group.notify(queue: .main) { done(states) }
    }

    private func status(_ kind: String, done: @escaping (Status) -> Void) {
        guard applies(kind) else { return done(.none) }
        switch kind {
        case "camera":
            done(Self.capture(AVCaptureDevice.authorizationStatus(for: .video)))
        case "microphone":
            done(Self.capture(AVCaptureDevice.authorizationStatus(for: .audio)))
        case "photos":
            done(Self.photos(Self.photosNow()))
        case "contacts":
            done(Self.contacts(CNContactStore.authorizationStatus(for: .contacts)))
        case "location":
            done(Self.location(locationNow()))
        case "notifications":
            UNUserNotificationCenter.current().getNotificationSettings { settings in
                done(Self.notifications(settings.authorizationStatus))
            }
        default:
            done(.none)
        }
    }

    private static func capture(_ s: AVAuthorizationStatus) -> Status {
        switch s {
        case .authorized: return .granted
        case .notDetermined: return .undetermined
        case .denied, .restricted: return .denied
        @unknown default: return .denied
        }
    }

    private static func photosNow() -> PHAuthorizationStatus {
        if #available(iOS 14, *) {
            return PHPhotoLibrary.authorizationStatus(for: .readWrite)
        }
        return PHPhotoLibrary.authorizationStatus()
    }

    private static func photos(_ s: PHAuthorizationStatus) -> Status {
        // iOS 14's "Selected Photos" (limited): some of them.
        if #available(iOS 14, *), s == .limited { return .partial }
        switch s {
        case .authorized: return .granted
        case .notDetermined: return .undetermined
        case .denied, .restricted: return .denied
        default: return .denied
        }
    }

    private static func contacts(_ s: CNAuthorizationStatus) -> Status {
        switch s {
        case .authorized: return .granted
        case .notDetermined: return .undetermined
        case .denied, .restricted: return .denied
        default:
            // iOS 18's .limited (raw value 4): some contacts chosen.
            return s.rawValue == 4 ? .partial : .denied
        }
    }

    private func locationNow() -> CLAuthorizationStatus {
        if #available(iOS 14, *) {
            return (locationManager ?? CLLocationManager()).authorizationStatus
        }
        return CLLocationManager.authorizationStatus()
    }

    private static func location(_ s: CLAuthorizationStatus) -> Status {
        switch s {
        case .authorizedAlways, .authorizedWhenInUse: return .granted
        case .notDetermined: return .undetermined
        case .denied, .restricted: return .denied
        @unknown default: return .denied
        }
    }

    private static func notifications(_ s: UNAuthorizationStatus) -> Status {
        switch s {
        case .authorized, .provisional: return .granted
        case .notDetermined: return .undetermined
        case .denied: return .denied
        default: return .granted // .ephemeral (App Clips)
        }
    }

    // --------------------------------------------------------------- ask

    private func ask(_ kind: String, done: @escaping (Bool) -> Void) {
        let main: (Bool) -> Void = { ok in DispatchQueue.main.async { done(ok) } }
        status(kind) { [weak self] s in
            guard let self = self else { return main(false) }
            // Only an undetermined kind gets the system prompt; iOS would
            // show nothing for the others anyway.
            guard s == .undetermined else { return main(s == .granted || s == .partial) }
            switch kind {
            case "camera":
                AVCaptureDevice.requestAccess(for: .video) { main($0) }
            case "microphone":
                AVCaptureDevice.requestAccess(for: .audio) { main($0) }
            case "photos":
                if #available(iOS 14, *) {
                    PHPhotoLibrary.requestAuthorization(for: .readWrite) { s in
                        let got = Self.photos(s)
                        main(got == .granted || got == .partial)
                    }
                } else {
                    PHPhotoLibrary.requestAuthorization { s in main(Self.photos(s) == .granted) }
                }
            case "contacts":
                CNContactStore().requestAccess(for: .contacts) { ok, _ in
                    let got = Self.contacts(CNContactStore.authorizationStatus(for: .contacts))
                    main(ok || got == .granted || got == .partial)
                }
            case "location":
                DispatchQueue.main.async { self.askLocation(main) }
            case "notifications":
                UNUserNotificationCenter.current()
                    .requestAuthorization(options: [.alert, .sound, .badge]) { ok, _ in main(ok) }
            default:
                main(false)
            }
        }
    }

    /// When in use; the answer comes through the delegate.
    private func askLocation(_ done: @escaping (Bool) -> Void) {
        let manager = locationManager ?? CLLocationManager()
        locationManager = manager
        manager.delegate = self
        locationAnswers.append(done)
        manager.requestWhenInUseAuthorization()
    }

    private func locationChanged() {
        let s = Self.location(locationNow())
        // The delegate is told once on being set too: wait for an answer.
        guard s != .undetermined, !locationAnswers.isEmpty else { return }
        let answers = locationAnswers
        locationAnswers = []
        for answer in answers { answer(s == .granted) }
    }

    @available(iOS 14, *)
    public func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        locationChanged()
    }

    public func locationManager(_ manager: CLLocationManager,
                                didChangeAuthorization status: CLAuthorizationStatus) {
        locationChanged()
    }
}
