package org.unifiedhub.truly_camera_roll

import android.os.Bundle
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodChannel
import org.unifiedhub.truly_camera.SharedCameraSettings

/**
 * The camera roll's Android side (the user asked, 2026-11-01: what Truly
 * Suite Camera and Truly Suite Photos share moved out of truly_camera, so
 * Photos holds no camera permission):
 *
 *   trustedmutuals/shared_camera_settings SharedCameraSettings.kt
 *   trulysuite/camera_launch  `how` -> "restored" (Android closed the app to
 *                             free memory and has now brought it back: it
 *                             kept this activity's saved state),
 *                             "fresh" (no saved state: the user closed it,
 *                             swiped it away, or it never ran), or
 *                             "unknown" (asked before Android said)
 *
 * (The user asked, 2026-11-14: "If the OS closed it to free memory then we
 * want to go back to the screen we were on, if the user closed the app ...
 * the photo or video camera screen".) Android hands back an activity's
 * saved state only when it recreates it after closing the process itself;
 * a mark written into it on every save tells the two apart.
 *
 * SharedCameraSettings keeps its package (org.unifiedhub.truly_camera), so
 * the apps' manifests that name SharedCameraSettingsProvider are unchanged.
 */
class TrulyCameraRollPlugin : FlutterPlugin, ActivityAware {
    private var channel: MethodChannel? = null
    private var binding: ActivityPluginBinding? = null

    /** What Android said at this activity's start; null until it did. */
    private var restored: Boolean? = null

    private val saveListener = object : ActivityPluginBinding.OnSaveInstanceStateListener {
        override fun onSaveInstanceState(bundle: Bundle) {
            bundle.putBoolean(MARK, true)
        }

        override fun onRestoreInstanceState(bundle: Bundle?) {
            restored = bundle?.getBoolean(MARK, false) == true
        }
    }

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        // Needs no activity: the provider answers our other apps, and this
        // asks theirs.
        SharedCameraSettings.register(engine.applicationContext, engine.binaryMessenger)
        channel = MethodChannel(engine.binaryMessenger, LAUNCH_CHANNEL).apply {
            setMethodCallHandler { call, result ->
                when (call.method) {
                    "how" -> result.success(
                        when (restored) {
                            true -> "restored"
                            false -> "fresh"
                            null -> "unknown"
                        },
                    )
                    else -> result.notImplemented()
                }
            }
        }
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addOnSaveStateListener(saveListener)
    }

    override fun onDetachedFromActivityForConfigChanges() = detach()

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) =
        onAttachedToActivity(binding)

    override fun onDetachedFromActivity() = detach()

    private fun detach() {
        binding?.removeOnSaveStateListener(saveListener)
        binding = null
    }

    private companion object {
        const val LAUNCH_CHANNEL = "trulysuite/camera_launch"
        const val MARK = "truly_camera_roll.saved"
    }
}
