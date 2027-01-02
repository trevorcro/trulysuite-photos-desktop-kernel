package org.unifiedhub.truly_media

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import androidx.core.content.FileProvider
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.io.File

/**
 * Our own FileProvider for a copied picture (the user asked, 2026-11-11: Copy
 * said "Could not copy it." in every standalone app because this channel had
 * no native side outside All In One). A subclass so it never clashes with an
 * app's own androidx FileProvider entry in the merged manifest. Authority
 * "<applicationId>.trulyclipimage", folders in res/xml/truly_clip_image_paths.
 */
class TrulyClipboardImageProvider : FileProvider()

/**
 * A picture onto the phone's clipboard, on the `trustedmutuals/clipboard_image`
 * channel (truly_media's services/image_clipboard.dart; the user asked,
 * 2026-10-17, moved into truly_media 2026-11-11 so every Truly app can copy a
 * picture, not just All In One, which keeps its own copy for now).
 *
 *   writeImage(bytes, mime) -> true when it is on the clipboard
 *
 * Android's clipboard holds a content:// URI, not bytes: the picture is
 * written to cache/clip/ and offered through our own FileProvider
 * ("<applicationId>.trulyclipimage"), readable by whichever app pastes it.
 * Only the newest copy is kept.
 */
class ClipboardImageChannel(private val activity: Activity) {
    companion object {
        const val CHANNEL = "trustedmutuals/clipboard_image"
        private const val TAG = "ClipboardImage"
    }

    fun register(messenger: BinaryMessenger) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "writeImage" -> {
                    val bytes = call.argument<ByteArray>("bytes")
                    val mime = call.argument<String>("mime") ?: "image/png"
                    if (bytes == null || bytes.isEmpty()) {
                        result.success(false)
                    } else {
                        result.success(write(bytes, mime))
                    }
                }
                else -> result.notImplemented()
            }
        }
    }

    private fun write(bytes: ByteArray, mime: String): Boolean = try {
        val dir = File(activity.cacheDir, "clip").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val ext = when (mime) {
            "image/jpeg" -> "jpg"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            else -> "png"
        }
        val file = File(dir, "picture-${System.currentTimeMillis()}.$ext")
        file.writeBytes(bytes)
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.trulyclipimage", file)
        val clip = ClipData("Picture", arrayOf(mime), ClipData.Item(uri))
        val manager = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(clip)
        true
    } catch (e: Exception) {
        Log.w(TAG, "could not copy the picture", e)
        false
    }
}
