package org.unifiedhub.truly_media

import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger

/**
 * The Truly media library's Android side (the user asked, 2026-10-21:
 * packages/truly_media, shared by the Camera, the editors, the file and
 * photo manager and, later, All In One), made with the activity once one is
 * attached:
 *
 *   trustedmutuals/media_save     MediaSaveChannel.kt: Android's "save as"
 *                                 screen, a video the phone can play
 *                                 (saving into shared folders is
 *                                 truly_folder_access's since 2026-12-19)
 *   trustedmutuals/clipboard_image ClipboardImageChannel.kt: a picture onto
 *                                 the clipboard (Copy in the picture viewer)
 *
 * The phone's own photos, videos and audio (trustedmutuals/media_library,
 * MediaLibraryChannel.kt) moved on to truly_media_library (the user asked,
 * 2026-10-26), with their READ_MEDIA_* permissions: saving the app's own
 * files needs none, so an app with truly_media alone asks for nothing to
 * read the user's photos. The same channel and calls as All In One's, so
 * the Dart code is unchanged. An app must not register both this plugin
 * and its own copies.
 */
class TrulyMediaPlugin : FlutterPlugin, ActivityAware {

    private var messenger: BinaryMessenger? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        messenger = engine.binaryMessenger
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        messenger = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) = attach(binding)

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = attach(binding)

    override fun onDetachedFromActivityForConfigChanges() {}

    override fun onDetachedFromActivity() {}

    private fun attach(binding: ActivityPluginBinding) {
        val messenger = messenger ?: return
        val save = MediaSaveChannel(binding.activity)
        save.register(messenger)
        // Android's "save as" screen answers here (2026-11-27).
        binding.addActivityResultListener { requestCode, resultCode, data ->
            save.onActivityResult(requestCode, resultCode, data)
        }
        ClipboardImageChannel(binding.activity).register(messenger)
    }
}
