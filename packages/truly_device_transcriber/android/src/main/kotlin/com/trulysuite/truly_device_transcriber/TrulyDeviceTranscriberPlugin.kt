package com.trulysuite.truly_device_transcriber

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionPart
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/**
 * The phone's on-device recogniser writing down a recorded piece of sound
 * (the user asked, 2026-11-13: Google's transcriber first, Whisper as the
 * fallback). Android 13's RecognizerIntent.EXTRA_AUDIO_SOURCE hands it our
 * audio through a pipe instead of the microphone; with
 * EXTRA_SEGMENTED_SESSION it answers segment by segment and says when the
 * audio is done; Android 14 adds each word's time (RecognitionPart).
 *
 * Only createOnDeviceSpeechRecognizer: nothing goes to a server. One piece
 * at a time (the chunked transcriber asks one by one); a second ask while
 * one runs is refused, and Whisper takes it.
 *
 * Methods on trulysuite/device_transcriber:
 *   available -> Boolean
 *   transcribe {path, lengthMs} -> {segments: [{text, words: [{text, ms}]}]}
 */
class TrulyDeviceTranscriberPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    private lateinit var channel: MethodChannel
    private lateinit var context: Context
    private val main = Handler(Looper.getMainLooper())
    private var busy = false

    /** A recording being written down as it is made; null when none is. */
    private var live: LiveSession? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "trulysuite/device_transcriber")
        channel.setMethodCallHandler(this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        live?.cancel()
        live = null
        channel.setMethodCallHandler(null)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "available" -> result.success(available())
            "transcribe" -> {
                val path = call.argument<String>("path")
                val lengthMs = (call.argument<Number>("lengthMs") ?: 30000).toLong()
                if (path == null || !available()) {
                    result.error("unavailable", "No on-device recogniser for files", null)
                } else if (busy) {
                    result.error("busy", "Already writing a piece down", null)
                } else if (live != null) {
                    // Recording now: the recogniser is the live session's.
                    result.error("busy", "Writing a recording down live", null)
                } else {
                    transcribe(path, lengthMs, result)
                }
            }
            // Live, as a recording is made (2026-11-15, LiveSession).
            "liveStart" -> {
                val rate = (call.argument<Number>("rate") ?: 16000).toInt()
                live?.cancel()
                live = null
                // Writing a recording down from its file now: that goes on,
                // and this recording is written down after instead.
                if (!available() || busy) {
                    result.success(false)
                } else {
                    val session = LiveSession(context, main, rate) { text ->
                        main.post { channel.invokeMethod("liveWords", text) }
                    }
                    if (session.start()) {
                        live = session
                        result.success(true)
                    } else {
                        result.success(false)
                    }
                }
            }
            "liveFeed" -> {
                (call.arguments as? ByteArray)?.let { live?.feed(it) }
                result.success(null)
            }
            "liveStop" -> {
                val session = live
                live = null
                if (session == null) {
                    result.success(null)
                } else {
                    session.stop { segments ->
                        result.success(segments?.let { mapOf("segments" to it) })
                    }
                }
            }
            "liveCancel" -> {
                live?.cancel()
                live = null
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    private fun available(): Boolean =
        Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    /** The PCM data of a WAV, with its sample rate and channel count. */
    private class Pcm(val data: ByteArray, val rate: Int, val channels: Int)

    private fun readWav(path: String): Pcm? {
        RandomAccessFile(File(path), "r").use { f ->
            val header = ByteArray(12)
            f.readFully(header)
            if (String(header, 0, 4) != "RIFF" || String(header, 8, 4) != "WAVE") return null
            var rate = 16000
            var channels = 1
            var bits = 16
            val id = ByteArray(4)
            val size = ByteArray(4)
            while (f.filePointer < f.length()) {
                f.readFully(id)
                f.readFully(size)
                val n = (size[0].toLong() and 0xff) or ((size[1].toLong() and 0xff) shl 8) or
                    ((size[2].toLong() and 0xff) shl 16) or ((size[3].toLong() and 0xff) shl 24)
                when (String(id)) {
                    "fmt " -> {
                        val fmt = ByteArray(n.toInt())
                        f.readFully(fmt)
                        channels = (fmt[2].toInt() and 0xff) or ((fmt[3].toInt() and 0xff) shl 8)
                        rate = (fmt[4].toInt() and 0xff) or ((fmt[5].toInt() and 0xff) shl 8) or
                            ((fmt[6].toInt() and 0xff) shl 16) or ((fmt[7].toInt() and 0xff) shl 24)
                        bits = (fmt[14].toInt() and 0xff) or ((fmt[15].toInt() and 0xff) shl 8)
                    }
                    "data" -> {
                        if (bits != 16) return null
                        val len = minOf(n, f.length() - f.filePointer).toInt()
                        val data = ByteArray(len)
                        f.readFully(data)
                        return Pcm(data, rate, channels)
                    }
                    else -> f.seek(f.filePointer + n + (n and 1))
                }
            }
        }
        return null
    }

    /**
     * Where to cut [pcm] so each stretch is one run of speech: the middle
     * of every pause of [PAUSE_MS] or more (the user's 30 s test,
     * 2026-11-15: the recogniser ended its session at the first short
     * pause and the rest of the piece was lost). Answers each stretch's
     * [Stretch.start, Stretch.end) byte range, frame-aligned, and how much
     * of it is sound, leaving out stretches with no sound at all.
     */
    private fun stretches(pcm: Pcm): List<Stretch> {
        val frameBytes = pcm.channels * 2
        val window = maxOf(1, pcm.rate * FRAME_MS / 1000) * frameBytes
        val count = pcm.data.size / window
        if (count < 2) return listOf(Stretch(0, pcm.data.size, 0))
        // Each 20 ms window's loudness (mean absolute sample).
        val level = DoubleArray(count) { i ->
            var sum = 0L
            var n = 0
            var at = i * window
            val end = at + window
            while (at + 1 < end) {
                val s = (pcm.data[at].toInt() and 0xff) or (pcm.data[at + 1].toInt() shl 8)
                sum += kotlin.math.abs(s.toShort().toInt())
                n++
                at += 2
            }
            if (n == 0) 0.0 else sum.toDouble() / n
        }
        val sorted = level.sortedArray()
        val floor = sorted[(count * 0.1).toInt()]
        val peak = sorted[minOf(count - 1, (count * 0.95).toInt())]
        // Nothing louder than the room: one stretch, the recogniser decides.
        if (peak < floor * 3 || peak < 200) return listOf(Stretch(0, pcm.data.size, 0))
        val quiet = maxOf(floor * 2, floor + (peak - floor) * 0.12)
        val silent = BooleanArray(count) { level[it] < quiet }
        val minRun = PAUSE_MS / FRAME_MS
        val cuts = mutableListOf<Int>()
        var i = 0
        while (i < count) {
            if (!silent[i]) { i++; continue }
            var j = i
            while (j < count && silent[j]) j++
            // A pause inside the piece (not its start or end) long enough.
            if (i > 0 && j < count && j - i >= minRun) cuts += (i + j) / 2
            i = j
        }
        val out = mutableListOf<Stretch>()
        var from = 0
        for (c in cuts + count) {
            val start = from * window
            val end = if (c == count) pcm.data.size else c * window
            // Only a stretch with some sound in it.
            val loud = (from until minOf(c, count)).count { !silent[it] }
            if (loud > 0) out += Stretch(start, end, loud * FRAME_MS)
            from = c
        }
        return if (out.isEmpty()) listOf(Stretch(0, pcm.data.size, 0)) else out
    }

    /** Bytes [start, end) of a piece, [loudMs] of it sound. */
    private data class Stretch(val start: Int, val end: Int, val loudMs: Int)

    private fun transcribe(path: String, lengthMs: Long, result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < 33) {
            result.error("unavailable", "Android 13 or later", null)
            return
        }
        val pcm = try {
            readWav(path)
        } catch (e: Exception) {
            null
        }
        if (pcm == null) {
            result.error("format", "Not a 16-bit WAV", null)
            return
        }
        busy = true
        val bytesPerMs = pcm.rate * pcm.channels * 2 / 1000.0
        val parts = stretches(pcm)
        Log.i(TAG, "piece $lengthMs ms: ${parts.size} stretches")
        val segments = mutableListOf<Map<String, Any>>()
        var missed = 0
        var lastError: String? = null
        // One recogniser for the whole piece (2026-11-15: a new one per
        // stretch lost its connection to the service, and the stretches
        // after the second pause came back empty); made again after an
        // error.
        var recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)

        // One stretch at a time, each a session of its own, so the
        // recogniser ending at a pause loses nothing after it.
        fun run(index: Int) {
            if (index >= parts.size) {
                busy = false
                try { recognizer.destroy() } catch (_: Exception) {}
                Log.i(TAG, "piece done: ${segments.size} segments, $missed missed")
                // A stretch with speech in it that came back with nothing:
                // the whole piece goes to the app's own transcriber, rather
                // than a transcript with a hole in it.
                if (missed > 0) {
                    result.error("missed", lastError ?: "a stretch came back empty", null)
                } else {
                    result.success(mapOf("segments" to segments))
                }
                return
            }
            val part = parts[index]
            val offsetMs = (part.start / bytesPerMs).toLong()
            val spanMs = ((part.end - part.start) / bytesPerMs).toLong()
            session(recognizer, pcm, part.start, part.end, offsetMs, spanMs) { got, error ->
                segments += got
                if (error != null) {
                    lastError = error
                    try { recognizer.destroy() } catch (_: Exception) {}
                    recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                }
                // Half a second or more of sound and no words: missed.
                if (got.isEmpty() && (error != null || part.loudMs >= MISSED_MS)) missed++
                Log.i(TAG, "stretch $index at $offsetMs ms ($spanMs ms, ${part.loudMs} ms sound): " +
                    "${got.size} segments${if (error != null) ", $error" else ""}")
                // Already missed one: the rest would be thrown away anyway.
                if (missed > 0) {
                    run(parts.size)
                } else {
                    // A moment before the next session, so the recogniser
                    // is free again.
                    main.postDelayed({ run(index + 1) }, GAP_MS)
                }
            }
        }
        run(0)
    }

    /**
     * One recogniser session on [pcm]'s bytes [start, end), with a little
     * silence after so it closes cleanly. Its words are timed from the
     * piece's start ([offsetMs] added); a segment with no word times gets
     * the stretch's span. [done] hears the segments and the error, if any
     * (no speech found is not one).
     */
    private fun session(
        recognizer: SpeechRecognizer,
        pcm: Pcm,
        start: Int,
        end: Int,
        offsetMs: Long,
        spanMs: Long,
        done: (List<Map<String, Any>>, String?) -> Unit,
    ) {
        val pipe = ParcelFileDescriptor.createPipe()
        val tail = ByteArray(((pcm.rate * pcm.channels * 2) * TAIL_MS / 1000) and 1.inv())
        // The audio goes in from its own thread: the pipe holds only so much.
        Thread {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use {
                    it.write(pcm.data, start, end - start)
                    it.write(tail)
                }
            } catch (_: Exception) {
                // The recogniser stopped reading (an error): nothing more to do.
            }
        }.start()

        val segments = mutableListOf<Map<String, Any>>()
        var finished = false
        lateinit var timeout: Runnable

        fun finish(error: String?) {
            if (finished) return
            finished = true
            main.removeCallbacks(timeout)
            // Timed out: the session is stopped (the recogniser is kept).
            if (error == "timed out") {
                try { recognizer.cancel() } catch (_: Exception) {}
            }
            try { pipe[0].close() } catch (_: Exception) {}
            done(segments, error)
        }
        timeout = Runnable { finish("timed out") }

        fun take(bundle: Bundle?) {
            if (bundle == null) return
            val text = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            val words = mutableListOf<Map<String, Any>>()
            if (Build.VERSION.SDK_INT >= 34) {
                val parts = bundle.getParcelableArrayList(
                    SpeechRecognizer.RECOGNITION_PARTS, RecognitionPart::class.java,
                )
                parts?.forEach { p ->
                    val word = (p.formattedText ?: p.rawText).trim()
                    if (word.isNotEmpty()) {
                        words += mapOf("text" to word, "ms" to p.timestampMillis + offsetMs)
                    }
                }
            }
            if (text.isNotEmpty() || words.isNotEmpty()) {
                segments += mapOf(
                    "text" to text,
                    "words" to words,
                    "startMs" to offsetMs,
                    "endMs" to offsetMs + spanMs,
                )
            }
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onSegmentResults(segmentResults: Bundle) = take(segmentResults)
            override fun onEndOfSegmentedSession() = finish(null)
            override fun onResults(results: Bundle?) {
                take(results)
                finish(null)
            }
            override fun onError(error: Int) {
                // No speech in this stretch: not a failure, just nothing.
                val quiet = error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                finish(if (quiet || segments.isNotEmpty()) null else "error $error")
            }
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, pcm.channels)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, pcm.rate)
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            if (Build.VERSION.SDK_INT >= 34) {
                putExtra(RecognizerIntent.EXTRA_REQUEST_WORD_TIMING, true)
            }
        }
        // Twice the stretch's length and 10 s more: then it counts as failed.
        main.postDelayed(timeout, spanMs * 2 + 10000)
        try {
            recognizer.startListening(intent)
        } catch (e: Exception) {
            finish(e.message ?: "start failed")
        }
    }

    private companion object {
        const val TAG = "TrulyDeviceTranscriber"

        /** Loudness is measured over windows this long. */
        const val FRAME_MS = 20

        /** A quiet this long or longer is a pause to cut at. */
        const val PAUSE_MS = 300

        /** Silence after each stretch, so the recogniser closes it cleanly. */
        const val TAIL_MS = 400

        /** A stretch with this much sound in it is expected to have words. */
        const val MISSED_MS = 500

        /** The wait between one stretch's session and the next. */
        const val GAP_MS = 150L
    }
}
