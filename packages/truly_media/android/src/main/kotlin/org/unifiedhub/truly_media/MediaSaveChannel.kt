package org.unifiedhub.truly_media

import android.app.Activity
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.io.File

/**
 * Saves a sound recording into the phone's Music, in a "Truly"
 * folder, on the `trustedmutuals/media_save` channel (the Camera place's
 * Record Audio, services/camera_media_io.dart).
 *
 *   saveAudio(path, name, mime, relativePath?) -> true when it was saved
 *   (relativePath: another place under Music, chosen on the Camera's
 *   Folders page)
 *
 * Android 10 and later add it through MediaStore, which needs no
 * permission. Older Android copies it into the public Music folder, which
 * needs storage permission the app may not have; then it answers false
 * and the app says so. Runs off the main thread.
 */
class MediaSaveChannel(private val activity: Activity) {
    companion object {
        const val CHANNEL = "trustedmutuals/media_save"
        private const val TAG = "MediaSave"
        private const val FOLDER = "Truly"
        /** The one folder in Download every Truly app saves to (2026-11-27). */
        private const val TRULY_SUITE = "TrulySuite"
        private const val SAVE_AS_REQUEST = 7461
    }

    /** The channel, to tell Dart how far a shrink has got (shrinkProgress). */
    private var channel: MethodChannel? = null

    /** The shrinks running, by the job id Dart gave, for cancelShrink. */
    private val shrinks = HashMap<String, androidx.media3.transformer.Transformer>()

    /** Each running shrink's own call, answered once, by its job id. */
    private val shrinkResults = HashMap<String, MethodChannel.Result>()

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun register(messenger: BinaryMessenger) {
        val made = MethodChannel(messenger, CHANNEL)
        channel = made
        made.setMethodCallHandler { call, result ->
            when (call.method) {
                "saveAudio" -> {
                    val path = call.argument<String>("path")
                    val name = call.argument<String>("name") ?: "recording.m4a"
                    val mime = call.argument<String>("mime") ?: "audio/mp4"
                    // The Camera's Folders page may choose another place
                    // under Music ("Music/Interviews"; 2026-10-15).
                    val place = audioPlace(call.argument<String>("relativePath"))
                    if (path == null) {
                        result.success(false)
                        return@setMethodCallHandler
                    }
                    Thread {
                        val ok = try {
                            saveAudio(File(path), name, mime, place)
                        } catch (e: Throwable) {
                            Log.w(TAG, "save failed", e)
                            false
                        }
                        activity.runOnUiThread { result.success(ok) }
                    }.start()
                }
                // Any file into the phone's Downloads ("Download
                // AllContacts.VCF", 2026-10-08): no permission on Android
                // 10+, the public folder before.
                "saveDownload" -> {
                    val path = call.argument<String>("path")
                    val name = call.argument<String>("name") ?: "download"
                    val mime = call.argument<String>("mime") ?: "application/octet-stream"
                    if (path == null) {
                        result.success(false)
                        return@setMethodCallHandler
                    }
                    Thread {
                        val ok = try {
                            saveDownload(File(path), name, mime)
                        } catch (e: Throwable) {
                            Log.w(TAG, "download save failed", e)
                            false
                        }
                        activity.runOnUiThread { result.success(ok) }
                    }.start()
                }
                // Into Download/TrulySuite, the one folder every Truly app
                // saves to (the user asked, 2026-11-27: "put all files
                // directly ... in a TrulySuite folder - no sub folders";
                // the phone's top folder needs All files access, which
                // Google Play refuses, so Download/TrulySuite). No
                // permission on Android 10+. Answers the name it got, or
                // null.
                "saveTrulySuite" -> {
                    val path = call.argument<String>("path")
                    val name = call.argument<String>("name") ?: "file"
                    val mime = call.argument<String>("mime") ?: "application/octet-stream"
                    if (path == null) {
                        result.success(null)
                        return@setMethodCallHandler
                    }
                    Thread {
                        val got = try {
                            saveTrulySuite(File(path), name, mime)
                        } catch (e: Throwable) {
                            Log.w(TAG, "TrulySuite save failed", e)
                            null
                        }
                        activity.runOnUiThread { result.success(got) }
                    }.start()
                }
                // Android's own "save as" screen for this one file (any
                // folder, Drive, an SD card; no permission). Answers true
                // when saved, false when they backed out.
                "saveAs" -> {
                    val path = call.argument<String>("path")
                    val name = call.argument<String>("name") ?: "file"
                    val mime = call.argument<String>("mime") ?: "application/octet-stream"
                    if (path == null || pendingSaveAs != null) {
                        result.success(false)
                        return@setMethodCallHandler
                    }
                    pendingSaveAs = File(path) to result
                    try {
                        activity.startActivityForResult(
                            android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT)
                                .addCategory(android.content.Intent.CATEGORY_OPENABLE)
                                .setType(mime)
                                .putExtra(android.content.Intent.EXTRA_TITLE, name),
                            SAVE_AS_REQUEST,
                        )
                    } catch (e: Throwable) {
                        Log.w(TAG, "saveAs could not open", e)
                        pendingSaveAs = null
                        result.success(false)
                    }
                }
                "toH264" -> {
                    val input = call.argument<String>("input")
                    val output = call.argument<String>("output")
                    if (input == null || output == null) {
                        result.success(false)
                        return@setMethodCallHandler
                    }
                    toH264(File(input), output, result)
                }
                "shrinkVideo" -> {
                    val input = call.argument<String>("input")
                    val output = call.argument<String>("output")
                    val height = call.argument<Int>("height") ?: 480
                    val bitrate = call.argument<Int>("bitrate") ?: 600000
                    if (input == null || output == null) {
                        result.success(false)
                        return@setMethodCallHandler
                    }
                    // A job id: its progress told back, and it can be
                    // cancelled (the user asked, 2026-11-18).
                    val job = call.argument<String>("job")
                    shrinkVideo(File(input), output, height, bitrate, job, result)
                }
                // A shrink stopped (the pending bubble's Cancel): it
                // answers false, its output left half made.
                "cancelShrink" -> {
                    val job = call.argument<String>("job")
                    val running = if (job == null) null else shrinks[job]
                    try {
                        running?.cancel()
                    } catch (e: Throwable) {
                        Log.w(TAG, "cancelShrink", e)
                    }
                    // Transformer calls no listener on cancel(): the
                    // shrink's own call answered here.
                    if (job != null) shrinkResults.remove(job)?.success(false)
                    result.success(running != null)
                }
                else -> result.notImplemented()
            }
        }
    }

    /**
     * [input] made again as an H.264 + AAC .mp4 at [output] by the phone's
     * own encoder (Media3 Transformer), the way WhatsApp and other apps take
     * a video; answers true when it is done (the user asked, 2026-10-05:
     * WhatsApp did not know the videos the app made). The app's ffmpeg has
     * no H.264 encoder, so this is the step after it. Rotation is kept.
     * Transformer runs on this (main) thread's looper.
     */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    private fun toH264(input: File, output: String, result: MethodChannel.Result) {
        if (!input.exists()) {
            result.success(false)
            return
        }
        try {
            val transformer = androidx.media3.transformer.Transformer.Builder(activity)
                .setVideoMimeType(androidx.media3.common.MimeTypes.VIDEO_H264)
                .setAudioMimeType(androidx.media3.common.MimeTypes.AUDIO_AAC)
                .addListener(object : androidx.media3.transformer.Transformer.Listener {
                    override fun onCompleted(
                        composition: androidx.media3.transformer.Composition,
                        exportResult: androidx.media3.transformer.ExportResult,
                    ) {
                        result.success(true)
                    }

                    override fun onError(
                        composition: androidx.media3.transformer.Composition,
                        exportResult: androidx.media3.transformer.ExportResult,
                        exportException: androidx.media3.transformer.ExportException,
                    ) {
                        Log.w(TAG, "toH264 failed", exportException)
                        result.success(false)
                    }
                })
                .build()
            transformer.start(
                androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(input)),
                output,
            )
        } catch (e: Throwable) {
            Log.w(TAG, "toH264 could not start", e)
            result.success(false)
        }
    }

    /**
     * [input] made smaller to send (the user asked, 2026-10-28: less
     * bandwidth): at most [height] lines tall (the width follows), H.264 at
     * [bitrate] bits a second, AAC sound, by the phone's own encoder (Media3
     * Transformer, as toH264). Answers true when it is done.
     *
     * With a [job] id (the user asked, 2026-11-18: a percentage that rises
     * in the chat while it works): Transformer's own progress (getProgress,
     * 0 to 100) told to Dart every 300 ms as shrinkProgress {job,
     * progress}, and cancelShrink {job} stops it. Transformer cannot carry
     * on from part way: a stopped shrink starts again from the beginning.
     */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    private fun shrinkVideo(
        input: File,
        output: String,
        height: Int,
        bitrate: Int,
        job: String?,
        given: MethodChannel.Result,
    ) {
        // Answered once only: by the listener, or by cancelShrink.
        var answered = false
        val result = object : MethodChannel.Result {
            override fun success(value: Any?) {
                if (answered) return
                answered = true
                if (job != null) {
                    shrinks.remove(job)
                    shrinkResults.remove(job)
                }
                given.success(value)
            }

            override fun error(code: String, message: String?, details: Any?) =
                success(false)

            override fun notImplemented() = success(false)
        }
        if (!input.exists()) {
            result.success(false)
            return
        }
        try {
            val item = androidx.media3.transformer.EditedMediaItem.Builder(
                androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(input)),
            ).setEffects(
                androidx.media3.transformer.Effects(
                    listOf(),
                    listOf(androidx.media3.effect.Presentation.createForHeight(height)),
                ),
            ).build()
            val encoders = androidx.media3.transformer.DefaultEncoderFactory.Builder(activity)
                .setRequestedVideoEncoderSettings(
                    androidx.media3.transformer.VideoEncoderSettings.Builder()
                        .setBitrate(bitrate)
                        .build(),
                )
                .build()
            val transformer = androidx.media3.transformer.Transformer.Builder(activity)
                .setVideoMimeType(androidx.media3.common.MimeTypes.VIDEO_H264)
                .setAudioMimeType(androidx.media3.common.MimeTypes.AUDIO_AAC)
                .setEncoderFactory(encoders)
                .addListener(object : androidx.media3.transformer.Transformer.Listener {
                    override fun onCompleted(
                        composition: androidx.media3.transformer.Composition,
                        exportResult: androidx.media3.transformer.ExportResult,
                    ) {
                        result.success(true)
                    }

                    override fun onError(
                        composition: androidx.media3.transformer.Composition,
                        exportResult: androidx.media3.transformer.ExportResult,
                        exportException: androidx.media3.transformer.ExportException,
                    ) {
                        Log.w(TAG, "shrinkVideo failed", exportException)
                        result.success(false)
                    }
                })
                .build()
            if (job != null) {
                shrinks[job] = transformer
                shrinkResults[job] = result
            }
            transformer.start(item, output)
            if (job != null) {
                val holder = androidx.media3.transformer.ProgressHolder()
                val tell = object : Runnable {
                    override fun run() {
                        if (answered || shrinks[job] !== transformer) return
                        try {
                            if (transformer.getProgress(holder) ==
                                androidx.media3.transformer.Transformer.PROGRESS_STATE_AVAILABLE
                            ) {
                                channel?.invokeMethod(
                                    "shrinkProgress",
                                    mapOf("job" to job, "progress" to holder.progress),
                                )
                            }
                        } catch (e: Throwable) {
                            Log.w(TAG, "shrink progress", e)
                        }
                        main.postDelayed(this, 300)
                    }
                }
                main.postDelayed(tell, 300)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "shrinkVideo could not start", e)
            result.success(false)
        }
    }

    /** The file and call waiting on the "save as" screen. */
    private var pendingSaveAs: Pair<File, MethodChannel.Result>? = null

    /**
     * The "save as" screen answered (TrulyMediaPlugin passes every
     * activity result here); true when it was ours.
     */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?): Boolean {
        if (requestCode != SAVE_AS_REQUEST) return false
        val (source, result) = pendingSaveAs ?: return true
        pendingSaveAs = null
        val uri = data?.data
        if (resultCode != android.app.Activity.RESULT_OK || uri == null) {
            result.success(false)
            return true
        }
        Thread {
            val ok = try {
                activity.contentResolver.openOutputStream(uri, "w")?.use { out ->
                    source.inputStream().use { it.copyTo(out) }
                } != null
            } catch (e: Throwable) {
                Log.w(TAG, "saveAs write failed", e)
                false
            }
            activity.runOnUiThread { result.success(ok) }
        }.start()
        return true
    }

    /** [source] into Download/TrulySuite; the name it was given, or null. */
    private fun saveTrulySuite(source: File, name: String, mime: String): String? {
        if (!source.exists()) return null
        val place = "${Environment.DIRECTORY_DOWNLOADS}/$TRULY_SUITE"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = activity.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, place)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val collection =
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: return null
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { it.copyTo(out) }
                } ?: run {
                    resolver.delete(uri, null, null)
                    return null
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                // The name Android gave it ("photo (1).jpg" beside another).
                resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) return it.getString(0) ?: name
                }
                return name
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        }
        @Suppress("DEPRECATION")
        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), TRULY_SUITE)
        if (!folder.exists() && !folder.mkdirs()) return null
        var target = File(folder, name)
        var n = 1
        val dot = name.lastIndexOf('.')
        while (target.exists()) {
            target = File(folder, if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)")
            n++
        }
        source.copyTo(target)
        return target.name
    }

    private fun saveDownload(source: File, name: String, mime: String): Boolean {
        if (!source.exists()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = activity.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val collection =
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: return false
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { it.copyTo(out) }
                } ?: run {
                    resolver.delete(uri, null, null)
                    return false
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return true
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        }
        @Suppress("DEPRECATION")
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) return false
        source.copyTo(File(downloads, name), overwrite = true)
        return true
    }

    /**
     * Where a recording goes, under Music: [asked] when it is a place
     * there ("Music/Interviews"), else Music/Truly. MediaStore refuses
     * audio outside its own top folders, so nothing else is taken.
     */
    private fun audioPlace(asked: String?): String {
        val place = asked?.trim()?.trim('/')
        val music = Environment.DIRECTORY_MUSIC
        if (place.isNullOrEmpty() || place.contains("..")) return "$music/$FOLDER"
        return if (place == music || place.startsWith("$music/")) place else "$music/$FOLDER"
    }

    private fun saveAudio(source: File, name: String, mime: String, place: String): Boolean {
        if (!source.exists()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = activity.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, mime)
                put(MediaStore.Audio.Media.RELATIVE_PATH, place)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val collection =
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: return false
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { it.copyTo(out) }
                } ?: run {
                    resolver.delete(uri, null, null)
                    return false
                }
                values.clear()
                values.put(MediaStore.Audio.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return true
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        }
        @Suppress("DEPRECATION")
        val folder = File(Environment.getExternalStorageDirectory(), place)
        if (!folder.exists() && !folder.mkdirs()) return false
        source.copyTo(File(folder, name), overwrite = true)
        return true
    }
}
