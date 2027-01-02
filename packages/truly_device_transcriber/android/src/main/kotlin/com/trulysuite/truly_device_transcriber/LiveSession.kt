package com.trulysuite.truly_device_transcriber

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionPart
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue

/**
 * Sound written down as it is recorded (the user asked, 2026-11-15: "Why
 * not feed the transcriber while the microphone is recording it?"). The
 * app's recorder hands each bit of 16-bit mono sound it records to [feed];
 * it goes through a pipe to the on-device recogniser at the speed it was
 * spoken, real pauses and all, which is what the recogniser is built for.
 *
 * A session that ends early (the recogniser stopping at a pause) is
 * followed at once by another, fed from where the sound has got to; the
 * sound is held in [queue] meanwhile, so nothing waits on it. Words are
 * timed from the start of the recording. [words] hears the text so far,
 * the words being heard now after it, for the recording screen.
 *
 * Only on Android 13 or later, only the on-device recogniser: nothing
 * leaves the phone.
 */
internal class LiveSession(
    private val context: Context,
    private val main: Handler,
    private val rate: Int,
    private val words: (String) -> Unit,
) {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val segments = mutableListOf<Map<String, Any>>()
    private val bytesPerMs = rate * 2 / 1000.0

    /** Where the writer sends the sound: the session's pipe, or none between sessions. */
    @Volatile private var out: OutputStream? = null
    @Volatile private var written = 0L
    @Volatile private var writerDone = false
    @Volatile private var cancelled = false

    /** Given up (sessions failing at once, over and over): the sound is dropped. */
    @Volatile private var gaveUp = false
    private var quickEnds = 0

    /** How much of the sound the current session was given is speech-loud, in ms. */
    @Volatile private var sessionLoudMs = 0L

    /**
     * A session swallowed speech and gave back no words (2026-11-16: a 54 s
     * recording kept only its first sentence, the sessions after it ending
     * in errors). Logged only since 2026-11-17: the words heard are kept
     * all the same (see [finish]).
     */
    @Volatile private var missed = false

    private var recognizer: SpeechRecognizer? = null
    private var readEnd: ParcelFileDescriptor? = null
    private var sessionOpen = false
    private var sessions = 0
    private var stopped: ((List<Map<String, Any>>?) -> Unit)? = null
    private var finished = false
    private val stopTimeout = Runnable { finish() }

    private val writer = Thread {
        try {
            while (!cancelled) {
                val chunk = queue.take()
                if (chunk.isEmpty()) break // Stopped: all the sound is in.
                var sent = gaveUp
                while (!sent && !cancelled && !gaveUp) {
                    val o = out
                    if (o == null) {
                        Thread.sleep(20)
                        continue
                    }
                    try {
                        o.write(chunk)
                        written += chunk.size
                        if (loud(chunk)) sessionLoudMs += (chunk.size / bytesPerMs).toLong()
                        sent = true
                    } catch (_: IOException) {
                        // That session's pipe is closed: the next one takes it.
                        if (out === o) out = null
                        Thread.sleep(20)
                    }
                }
            }
        } catch (_: InterruptedException) {
        }
        writerDone = true
        // The end of the sound: the session reading it closes.
        try { out?.close() } catch (_: Exception) {}
        out = null
        main.post { if (!sessionOpen && stopped != null) finish() }
    }

    fun start(): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        writer.start()
        startSession()
        return true
    }

    fun feed(pcm: ByteArray) {
        if (!cancelled && stopped == null && pcm.isNotEmpty()) queue.put(pcm)
    }

    /**
     * All the sound is in: [done] hears every segment once the last is
     * written down, or null when it gave up (then the recording is written
     * down after, from the file).
     */
    fun stop(done: (List<Map<String, Any>>?) -> Unit) {
        stopped = done
        queue.put(ByteArray(0))
        // However the recogniser behaves, the answer comes within 20 s.
        main.postDelayed(stopTimeout, 20000)
        if (writerDone && !sessionOpen) finish()
    }

    fun cancel() {
        cancelled = true
        queue.put(ByteArray(0))
        writer.interrupt()
        close()
    }

    private fun finish() {
        if (finished) return
        finished = true
        main.removeCallbacks(stopTimeout)
        close()
        Log.i(TAG, "live done: $sessions sessions, ${segments.size} segments, gave up $gaveUp, missed $missed")
        // The words heard are kept whenever there are any (the user,
        // 2026-11-17: "it had all the text on the screen", so no need to
        // transcribe again after stopping); a session that heard sound and
        // said nothing ([missed]) no longer throws them all away. Only with
        // no words at all is the recording written down from its file;
        // "Transcribe again" is there for one that went wrong.
        stopped?.invoke(if (segments.isEmpty()) null else segments.toList())
    }

    private fun close() {
        try { out?.close() } catch (_: Exception) {}
        out = null
        try { readEnd?.close() } catch (_: Exception) {}
        readEnd = null
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
    }

    private fun startSession() {
        if (cancelled || finished) return
        // Stopped and every bit of sound already read: nothing left to hear.
        if (writerDone && stopped != null) {
            finish()
            return
        }
        val rec = recognizer ?: return
        val pipe = ParcelFileDescriptor.createPipe()
        // The writer is held between sessions, so this is exactly where the
        // new session's sound starts.
        val offsetMs = (written / bytesPerMs).toLong()
        sessions++
        sessionOpen = true
        sessionLoudMs = 0
        var ended = false
        val began = android.os.SystemClock.elapsedRealtime()
        // What this session gave back: its words kept, and the words it was
        // still hearing (shown live), kept if it ends before saying them.
        var gotWords = false
        var lastPartial = ""

        fun take(bundle: Bundle?) {
            if (bundle == null) return
            val text = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            val timed = mutableListOf<Map<String, Any>>()
            if (Build.VERSION.SDK_INT >= 34) {
                bundle.getParcelableArrayList(
                    SpeechRecognizer.RECOGNITION_PARTS, RecognitionPart::class.java,
                )?.forEach { p ->
                    val w = (p.formattedText ?: p.rawText).trim()
                    if (w.isNotEmpty()) timed += mapOf("text" to w, "ms" to p.timestampMillis + offsetMs)
                }
            }
            if (text.isEmpty() && timed.isEmpty()) return
            val endMs = (written / bytesPerMs).toLong()
            segments += mapOf("text" to text, "words" to timed, "startMs" to offsetMs, "endMs" to endMs)
            gotWords = true
            lastPartial = ""
            words(saidSoFar(null))
        }

        fun end(why: String, error: Int? = null) {
            if (ended) return
            ended = true
            sessionOpen = false
            val o = out
            out = null
            try { o?.close() } catch (_: Exception) {}
            try { pipe[0].close() } catch (_: Exception) {}
            val loudMs = sessionLoudMs
            // Ended before saying what it was hearing: those words are kept
            // (they were already on the screen).
            if (lastPartial.isNotEmpty()) {
                val endMs = (written / bytesPerMs).toLong()
                segments += mapOf(
                    "text" to lastPartial, "words" to emptyList<Map<String, Any>>(),
                    "startMs" to offsetMs, "endMs" to endMs,
                )
                gotWords = true
                lastPartial = ""
            }
            // Speech went in and nothing came out: the live words are not
            // the whole recording.
            if (!gotWords && loudMs >= MISSED_MS && !cancelled) missed = true
            Log.i(TAG, "live session $sessions at $offsetMs ms ended: $why " +
                "($loudMs ms sound, words $gotWords, missed $missed)")
            if (cancelled || finished) return
            // The service's connection in trouble (not "no speech" or "no
            // match"): a fresh recogniser for the next session.
            if (error != null && error != SpeechRecognizer.ERROR_NO_MATCH &&
                error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            ) {
                try { recognizer?.destroy() } catch (_: Exception) {}
                recognizer = try {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } catch (e: Exception) {
                    Log.i(TAG, "live recogniser again: ${e.message}")
                    null
                }
                if (recognizer == null) gaveUp = true
            }
            // Failing within a second, eight times running: given up.
            quickEnds = if (android.os.SystemClock.elapsedRealtime() - began < 1000) quickEnds + 1 else 0
            if (quickEnds >= 8) {
                gaveUp = true
                Log.i(TAG, "live gave up")
            }
            if (gaveUp || (writerDone && stopped != null)) {
                if (stopped != null && writerDone) finish()
            } else {
                // Ended early (a pause, an error): the next session goes on
                // from where the sound has got to.
                main.postDelayed({ startSession() }, 100)
            }
        }

        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {
                val now = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (now.isNotEmpty()) {
                    lastPartial = now
                    words(saidSoFar(now))
                }
            }
            override fun onSegmentResults(segmentResults: Bundle) = take(segmentResults)
            override fun onEndOfSegmentedSession() = end("end of session")
            override fun onResults(results: Bundle?) {
                take(results)
                end("results")
            }
            override fun onError(error: Int) = end("error $error", error)
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, rate)
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            if (Build.VERSION.SDK_INT >= 34) {
                putExtra(RecognizerIntent.EXTRA_REQUEST_WORD_TIMING, true)
            }
        }
        readEnd = pipe[0]
        try {
            rec.startListening(intent)
        } catch (e: Exception) {
            try { pipe[1].close() } catch (_: Exception) {}
            end("start failed: ${e.message}")
            return
        }
        // Only now does the writer send to this session.
        out = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
    }

    /** The words written down so far, and [now] (being heard) after them. */
    private fun saidSoFar(now: String?): String {
        val done = segments.joinToString(" ") { it["text"] as String }.trim()
        return if (now.isNullOrEmpty()) done else "$done $now".trim()
    }

    /** Whether [chunk] (16-bit mono) is louder than a quiet room: speech, likely. */
    private fun loud(chunk: ByteArray): Boolean {
        var sum = 0L
        var n = 0
        var at = 0
        while (at + 1 < chunk.size) {
            val s = (chunk[at].toInt() and 0xff) or (chunk[at + 1].toInt() shl 8)
            sum += kotlin.math.abs(s.toShort().toInt())
            n++
            at += 2
        }
        return n > 0 && sum / n >= LOUD_LEVEL
    }

    private companion object {
        const val TAG = "TrulyDeviceTranscriber"

        /** Mean absolute sample above which a bit of sound counts as speech. */
        const val LOUD_LEVEL = 500

        /** A session given this much speech and no words missed it. */
        const val MISSED_MS = 1500L
    }
}
