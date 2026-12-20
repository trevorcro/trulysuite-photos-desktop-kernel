package org.unifiedhub.truly_media

import android.app.Activity
import android.util.Log
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.io.File

/**
 * The `trustedmutuals/media_save` channel: Android's own "save as" screen
 * for one file (saveAs), and the phone's own encoder making a video H.264
 * (toH264) or smaller (shrinkVideo, cancelShrink). Saving into the
 * phone's shared folders through MediaStore (Download/TrulySuite, Music)
 * is truly_folder_access's public folders since 2026-12-19, the one
 * MediaStore writer; its three copies here (saveTrulySuite, saveAudio,
 * saveDownload) were deleted.
 */
class MediaSaveChannel(private val activity: Activity) {
    companion object {
        const val CHANNEL = "trustedmutuals/media_save"
        private const val TAG = "MediaSave"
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
}
