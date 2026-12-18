package org.unifiedhub.truly_media_library

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.PluginRegistry

/**
 * The phone's photo, video and audio library, Android side (out of
 * truly_media, the user asked, 2026-10-26, so the READ_MEDIA_* permissions
 * come only with this package: Truly Suite Camera, the Media Player, the
 * Files app later), made with the activity once one is attached:
 *
 *   trustedmutuals/media_library  MediaLibraryChannel.kt: the phone's own
 *                                 photos, videos and audio (the same
 *                                 channel and calls as All In One's and as
 *                                 truly_media's were, so the Dart code is
 *                                 unchanged)
 *
 * Android's answers (a move's consent, permission questions) come back
 * here. Saving (trustedmutuals/media_save) stays truly_media's: adding the
 * app's own files to the gallery needs no read permission. An app must not
 * register both this plugin and its own copy of the channel.
 */
class TrulyMediaLibraryPlugin :
    FlutterPlugin,
    ActivityAware,
    PluginRegistry.ActivityResultListener,
    PluginRegistry.RequestPermissionsResultListener {

    private var messenger: BinaryMessenger? = null
    private var binding: ActivityPluginBinding? = null
    private var permissions: Permissions? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        messenger = engine.binaryMessenger
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        messenger = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) = attach(binding)

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = attach(binding)

    override fun onDetachedFromActivityForConfigChanges() = detach()

    override fun onDetachedFromActivity() = detach()

    private fun attach(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addActivityResultListener(this)
        binding.addRequestPermissionsResultListener(this)
        val messenger = messenger ?: return
        val activity = binding.activity
        val asks = Permissions(activity).also { permissions = it }
        MediaLibraryChannel(activity) { wanted, then -> asks.withPermissions(wanted, then) }
            .register(messenger)
    }

    private fun detach() {
        binding?.removeActivityResultListener(this)
        binding?.removeRequestPermissionsResultListener(this)
        binding = null
        permissions = null
        MediaMoves.current = null
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean =
        MediaMoves.onActivityResult(requestCode, resultCode)

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean = this.permissions?.onResult(requestCode) ?: false
}

/**
 * Android's permission question for the channel, one at a time, as All In
 * One's PhoneChannel.withPermissions: [then] runs once it is answered (or
 * at once, when everything is allowed already); the caller checks what was
 * granted.
 */
internal class Permissions(private val activity: Activity) {
    companion object {
        const val CODE = 7431
    }

    private var pending: (() -> Unit)? = null

    fun withPermissions(wanted: Array<String>, then: () -> Unit) {
        val askable = wanted.filter {
            ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
        }
        if (askable.isEmpty() || pending != null) {
            then()
            return
        }
        pending = then
        ActivityCompat.requestPermissions(activity, askable.toTypedArray(), CODE)
    }

    /** True when the answer was ours. */
    fun onResult(requestCode: Int): Boolean {
        if (requestCode != CODE) return false
        val waiting = pending
        pending = null
        waiting?.invoke()
        return true
    }
}
