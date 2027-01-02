package org.unifiedhub.truly_panorama

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

/**
 * The phone's rotation for panoramas (2026-12-16, the user: "create the
 * panorama mode with full sphere support"). Android's GAME_ROTATION_VECTOR
 * (gyroscope + accelerometer, no compass: smooth, no magnetic jumps, its
 * heading arbitrary but steady), else ROTATION_VECTOR. Motion sensors need
 * no permission.
 *
 * trulysuite/panorama_motion (method):
 *   supported              true when the phone has either sensor
 *   absolute               true when only ROTATION_VECTOR is there (its
 *                          heading is magnetic north)
 * trulysuite/panorama_motion/events (event): while listened to, each
 *   reading as [w, x, y, z], the rotation from the phone's own axes (x
 *   right along the screen, y up along it, z out of the screen) to the
 *   world's (x east, y north, z up), about 50 a second.
 * trulysuite/panorama_motion/inertia (event, 2026-12-16, the user: the
 *   position box "makes all the difference - can we try to emulate
 *   something like that without AR?"): while listened to, each
 *   acceleration reading as [t seconds, wx, wy, wz, ax, ay, az, linear],
 *   the gyroscope's last turn (rad/s) and the acceleration (m/s²), both in
 *   the phone's own axes; linear 1 when gravity is taken out
 *   (TYPE_LINEAR_ACCELERATION), 0 for the raw accelerometer (gravity in,
 *   reading +9.8 up at rest: the Dart side takes it out). About 50 a
 *   second (under 200 Hz: no HIGH_SAMPLING_RATE_SENSORS).
 */
class TrulyPanoramaPlugin : FlutterPlugin, EventChannel.StreamHandler, SensorEventListener {
    private var context: Context? = null
    private var methods: MethodChannel? = null
    private var events: EventChannel? = null
    private var inertiaEvents: EventChannel? = null
    private val inertia = Inertia()
    private var sink: EventChannel.EventSink? = null
    private val quaternion = FloatArray(4)

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        methods = MethodChannel(binding.binaryMessenger, "trulysuite/panorama_motion").also {
            it.setMethodCallHandler { call, result ->
                when (call.method) {
                    "supported" -> result.success(sensor() != null)
                    "absolute" -> result.success(
                        manager()?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) == null &&
                            manager()?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null
                    )
                    else -> result.notImplemented()
                }
            }
        }
        events = EventChannel(binding.binaryMessenger, "trulysuite/panorama_motion/events").also {
            it.setStreamHandler(this)
        }
        inertiaEvents = EventChannel(binding.binaryMessenger, "trulysuite/panorama_motion/inertia").also {
            it.setStreamHandler(inertia)
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        stop()
        inertia.stop()
        methods?.setMethodCallHandler(null)
        events?.setStreamHandler(null)
        inertiaEvents?.setStreamHandler(null)
        methods = null
        events = null
        inertiaEvents = null
        context = null
    }

    /** The gyroscope and acceleration for the turning point's estimate. */
    private inner class Inertia : EventChannel.StreamHandler, SensorEventListener {
        private var sink: EventChannel.EventSink? = null
        private val turn = FloatArray(3)
        private var linear = true

        override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
            val m = manager()
            val gyro = m?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            val accel = m?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
                ?: m?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (m == null || gyro == null || accel == null) {
                events?.error("unsupported", "No gyroscope or accelerometer", null)
                return
            }
            linear = accel.type == Sensor.TYPE_LINEAR_ACCELERATION
            sink = events
            m.registerListener(this, gyro, 20_000)
            m.registerListener(this, accel, 20_000)
        }

        override fun onCancel(arguments: Any?) = stop()

        fun stop() {
            manager()?.unregisterListener(this)
            sink = null
        }

        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
                turn[0] = event.values[0]
                turn[1] = event.values[1]
                turn[2] = event.values[2]
                return
            }
            val out = sink ?: return
            out.success(
                doubleArrayOf(
                    event.timestamp / 1e9,
                    turn[0].toDouble(),
                    turn[1].toDouble(),
                    turn[2].toDouble(),
                    event.values[0].toDouble(),
                    event.values[1].toDouble(),
                    event.values[2].toDouble(),
                    if (linear) 1.0 else 0.0,
                )
            )
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun manager(): SensorManager? =
        context?.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private fun sensor(): Sensor? {
        val m = manager() ?: return null
        return m.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: m.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        sink = events
        val s = sensor()
        if (s == null) {
            events?.error("unsupported", "No rotation sensor on this phone", null)
            return
        }
        // About 50 a second (20 ms), steady enough for the capture's
        // "held still" test without flooding the channel.
        manager()?.registerListener(this, s, 20_000)
    }

    override fun onCancel(arguments: Any?) = stop()

    private fun stop() {
        manager()?.unregisterListener(this)
        sink = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        val out = sink ?: return
        SensorManager.getQuaternionFromVector(quaternion, event.values)
        out.success(
            doubleArrayOf(
                quaternion[0].toDouble(),
                quaternion[1].toDouble(),
                quaternion[2].toDouble(),
                quaternion[3].toDouble(),
            )
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
