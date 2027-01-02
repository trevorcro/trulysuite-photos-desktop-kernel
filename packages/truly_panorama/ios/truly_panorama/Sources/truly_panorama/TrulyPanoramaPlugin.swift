// The iPhone's rotation for panoramas (2026-12-16, the user: "ADD IPHONE
// MOTION CODE"): the same channels as Android's TrulyPanoramaPlugin.kt.
// CoreMotion's device motion (gyroscope + accelerometer fused by iOS) in the
// xArbitraryZVertical frame: like Android's game rotation vector, no
// compass, its heading arbitrary but steady. Device motion needs no
// permission and no Info.plist entry (only activity and the pedometer do).
//
// trulysuite/panorama_motion (method):
//   supported   true when the iPhone has device motion (a gyroscope)
//   absolute    always false (the heading is arbitrary, not north)
// trulysuite/panorama_motion/events (event): while listened to, each
//   reading as [w, x, y, z], the rotation from the phone's own axes (x
//   right along the screen, y up along it, z out of the screen) to the
//   world's (z up), about 50 a second. CMAttitude's quaternion is that
//   rotation already, the same as Android's for the same pose.
// trulysuite/panorama_motion/inertia (event, 2026-12-16: the turning
//   point's estimate, the position box without AR): each reading as
//   [t seconds, wx, wy, wz, ax, ay, az, 1], rotationRate (rad/s) and the
//   acceleration with gravity out in m/s², both in the phone's axes, as
//   Android's: userAcceleration is in g and the other way round (an iPhone
//   lying still face up reads -1 g on z, an Android phone +9.8), so it is
//   turned to Android's sign. The same device motion feeds both streams.
import CoreMotion
import Flutter
import UIKit

public class TrulyPanoramaPlugin: NSObject, FlutterPlugin, FlutterStreamHandler {
    private let motion = CMMotionManager()
    private let queue: OperationQueue = {
        let q = OperationQueue()
        q.name = "trulysuite.panorama_motion"
        q.maxConcurrentOperationCount = 1
        return q
    }()
    private var sink: FlutterEventSink?
    private var inertiaSink: FlutterEventSink?
    private lazy var inertia = InertiaHandler(owner: self)

    public static func register(with registrar: FlutterPluginRegistrar) {
        let instance = TrulyPanoramaPlugin()
        let methods = FlutterMethodChannel(
            name: "trulysuite/panorama_motion",
            binaryMessenger: registrar.messenger())
        registrar.addMethodCallDelegate(instance, channel: methods)
        let events = FlutterEventChannel(
            name: "trulysuite/panorama_motion/events",
            binaryMessenger: registrar.messenger())
        events.setStreamHandler(instance)
        let inertiaEvents = FlutterEventChannel(
            name: "trulysuite/panorama_motion/inertia",
            binaryMessenger: registrar.messenger())
        inertiaEvents.setStreamHandler(instance.inertia)
    }

    public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        switch call.method {
        case "supported":
            result(motion.isDeviceMotionAvailable)
        case "absolute":
            result(false)
        default:
            result(FlutterMethodNotImplemented)
        }
    }

    public func onListen(withArguments arguments: Any?,
                         eventSink events: @escaping FlutterEventSink) -> FlutterError? {
        guard motion.isDeviceMotionAvailable else {
            return FlutterError(code: "unsupported",
                                message: "No rotation sensor on this phone",
                                details: nil)
        }
        sink = events
        startIfNeeded()
        return nil
    }

    public func onCancel(withArguments arguments: Any?) -> FlutterError? {
        sink = nil
        stopIfUnused()
        return nil
    }

    fileprivate func listenInertia(_ events: @escaping FlutterEventSink) -> FlutterError? {
        guard motion.isDeviceMotionAvailable else {
            return FlutterError(code: "unsupported",
                                message: "No gyroscope on this phone",
                                details: nil)
        }
        inertiaSink = events
        startIfNeeded()
        return nil
    }

    fileprivate func cancelInertia() {
        inertiaSink = nil
        stopIfUnused()
    }

    /// One device motion for both streams, started by the first listener.
    private func startIfNeeded() {
        if motion.isDeviceMotionActive { return }
        // About 50 a second, as on Android.
        motion.deviceMotionUpdateInterval = 1.0 / 50.0
        motion.startDeviceMotionUpdates(using: .xArbitraryZVertical, to: queue) {
            [weak self] data, _ in
            guard let self = self, let data = data else { return }
            let q = data.attitude.quaternion
            let reading: [Double] = [q.w, q.x, q.y, q.z]
            let w = data.rotationRate
            let a = data.userAcceleration
            let g = 9.80665
            let felt: [Double] = [data.timestamp, w.x, w.y, w.z,
                                  -a.x * g, -a.y * g, -a.z * g, 1]
            // Flutter's channels are answered on the main thread.
            DispatchQueue.main.async {
                self.sink?(reading)
                self.inertiaSink?(felt)
            }
        }
    }

    private func stopIfUnused() {
        if sink == nil && inertiaSink == nil {
            motion.stopDeviceMotionUpdates()
        }
    }
}

/// The inertia channel's stream handler, the plugin's device motion shared.
private class InertiaHandler: NSObject, FlutterStreamHandler {
    weak var owner: TrulyPanoramaPlugin?

    init(owner: TrulyPanoramaPlugin) {
        self.owner = owner
    }

    func onListen(withArguments arguments: Any?,
                  eventSink events: @escaping FlutterEventSink) -> FlutterError? {
        return owner?.listenInertia(events)
    }

    func onCancel(withArguments arguments: Any?) -> FlutterError? {
        owner?.cancelInertia()
        return nil
    }
}
