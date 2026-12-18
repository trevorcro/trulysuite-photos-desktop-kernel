package org.unifiedhub.truly_media_library

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors

/**
 * The phone's own photos, videos and audio for the Camera place (the user
 * asked, 2026-10-10; lib/src/phone_media_library.dart): the folders that
 * hold them, on the phone's storage and on an SD card or USB drive
 * (MediaStore's other volumes), what is in the folders chosen, a small
 * picture of one, and a copy of one to send or share. Read only.
 *
 * `folders`: every folder with media, each {id, name, path, volume,
 * removable, photos, videos, audio}. `items` {folders?, removable, limit}:
 * the newest first, from the folders named (all of them when none are),
 * each {id (content uri), name, mime, kind, takenAt, size, duration,
 * folder, removable}. `thumbnail` {uri, size}: JPEG bytes. `copy` {uri,
 * name}: a file in the cache. `ask` {audio}: the permissions to read them.
 */
/** Used by TrulyMediaLibraryPlugin's activity result. */
object MediaMoves {
    const val CODE = 7422

    @Volatile
    var current: MediaLibraryChannel? = null

    fun onActivityResult(requestCode: Int, resultCode: Int): Boolean =
        current?.moveResult(requestCode, resultCode) ?: false
}

class MediaLibraryChannel(
    private val activity: Activity,
    private val withPermissions: (Array<String>, () -> Unit) -> Unit,
) {
    private val io = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    fun register(messenger: BinaryMessenger) {
        MediaMoves.current = this
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "ask" -> ask(call.argument<Boolean>("audio") == true, result)
                "granted" -> result.success(mapOf("visual" to canRead(visual = true), "audio" to canRead(visual = false)))
                "folders" -> background(result) { folders() }
                // Moves items into a folder (the Photo Filer's Keep and Trash folders;
                // the user asked, 2026-10-16): the same ids, dates and all.
                "move" -> move(call.argument<List<String>>("uris") ?: emptyList(), call.argument<String>("relativePath") ?: "", result)
                "items" -> background(result) { items(call) }
                "thumbnail" -> background(result) {
                    thumbnail(Uri.parse(call.argument<String>("uri")), call.argument<Int>("size") ?: 256)
                }
                "frames" -> background(result) {
                    frames(
                        Uri.parse(call.argument<String>("uri")),
                        call.argument<Int>("count") ?: 5,
                        call.argument<Int>("size") ?: 256,
                    )
                }
                "copy" -> background(result) {
                    copy(Uri.parse(call.argument<String>("uri")), call.argument<String>("name") ?: "media")
                }
                else -> result.notImplemented()
            }
        }
    }

    private var pendingMove: Triple<List<Uri>, String, MethodChannel.Result>? = null
    private var movedSoFar = 0

    private fun move(uris: List<String>, relative: String, result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < 29 || relative.isEmpty() || uris.isEmpty()) {
            result.success(0)
            return
        }
        val rel = if (relative.endsWith("/")) relative else "$relative/"
        io.execute {
            val (done, blocked) = applyMove(uris.map { Uri.parse(it) }, rel)
            main.post {
                if (blocked.isEmpty()) {
                    result.success(done)
                } else if (Build.VERSION.SDK_INT >= 30) {
                    // Files the app did not make: Android asks the user, once.
                    try {
                        pendingMove = Triple(blocked, rel, result)
                        movedSoFar = done
                        val request = MediaStore.createWriteRequest(activity.contentResolver, blocked)
                        activity.startIntentSenderForResult(request.intentSender, MediaMoves.CODE, null, 0, 0, 0)
                    } catch (e: Exception) {
                        pendingMove = null
                        result.success(done)
                    }
                } else {
                    result.success(done)
                }
            }
        }
    }

    private fun applyMove(list: List<Uri>, rel: String): Pair<Int, List<Uri>> {
        val values = android.content.ContentValues().apply { put(MediaStore.MediaColumns.RELATIVE_PATH, rel) }
        var done = 0
        val blocked = mutableListOf<Uri>()
        for (u in list) {
            try {
                if (activity.contentResolver.update(u, values, null, null) > 0) done++
            } catch (e: SecurityException) {
                blocked += u
            } catch (e: Exception) {
            }
        }
        return done to blocked
    }

    /** The user's answer to Android's question about moving files. */
    fun moveResult(requestCode: Int, resultCode: Int): Boolean {
        if (requestCode != MediaMoves.CODE) return false
        val pending = pendingMove ?: return true
        pendingMove = null
        val (uris, rel, result) = pending
        if (resultCode != Activity.RESULT_OK) {
            result.success(movedSoFar)
            return true
        }
        io.execute {
            val (done, _) = applyMove(uris, rel)
            main.post { result.success(movedSoFar + done) }
        }
        return true
    }

    private fun background(result: MethodChannel.Result, block: () -> Any?) {
        io.execute {
            val answer = try {
                Result.success(block())
            } catch (e: Exception) {
                Result.failure(e)
            }
            main.post {
                answer.fold(
                    { result.success(it) },
                    { result.error("media_library", it.message ?: it.javaClass.simpleName, null) },
                )
            }
        }
    }

    // ------------------------------------------------------------ permission

    private fun visualPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 33) {
        arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    } else {
        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun audioPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 33) {
        arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
    } else {
        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun canRead(visual: Boolean): Boolean {
        val wanted = if (visual) visualPermissions() else audioPermissions()
        if (wanted.all { granted(it) }) return true
        // Android 14's "Allow limited access": the photos chosen only.
        return visual && Build.VERSION.SDK_INT >= 34 &&
            granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED

    private fun ask(audio: Boolean, result: MethodChannel.Result) {
        val wanted = (visualPermissions() + if (audio) audioPermissions() else emptyArray()).distinct().toTypedArray()
        withPermissions(wanted) {
            result.success(mapOf("visual" to canRead(visual = true), "audio" to canRead(visual = false)))
        }
    }

    // --------------------------------------------------------------- reading

    /** Every MediaStore volume: the phone's own first, then removable ones. */
    private fun volumes(): List<String> = if (Build.VERSION.SDK_INT >= 29) {
        MediaStore.getExternalVolumeNames(activity).sortedBy { if (it == MediaStore.VOLUME_EXTERNAL_PRIMARY) 0 else 1 }
    } else {
        listOf("external")
    }

    private fun removable(volume: String) =
        Build.VERSION.SDK_INT >= 29 && volume != MediaStore.VOLUME_EXTERNAL_PRIMARY && volume != "external"

    private class Source(val kind: String, val uri: Uri)

    private fun sources(volume: String, visual: Boolean, audio: Boolean): List<Source> = buildList {
        if (visual) {
            add(Source("photo", MediaStore.Images.Media.getContentUri(volume)))
            add(Source("video", MediaStore.Video.Media.getContentUri(volume)))
        }
        if (audio) add(Source("audio", MediaStore.Audio.Media.getContentUri(volume)))
    }

    /** Where a row's file sits: its folder's path ("DCIM/Camera/"), and the folder's own name. */
    private fun folderOf(relative: String?, data: String?): Pair<String, String> {
        val path = when {
            !relative.isNullOrEmpty() -> relative
            !data.isNullOrEmpty() -> File(data).parent?.let { "$it/" } ?: ""
            else -> ""
        }
        val name = path.trimEnd('/').substringAfterLast('/').ifEmpty { path.trimEnd('/') }
        return path to name
    }

    private fun relativeColumn() = if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH else null

    private fun folders(): List<Map<String, Any>> {
        val visual = canRead(visual = true)
        val audio = canRead(visual = false)
        data class Folder(val id: String, val name: String, val path: String, val volume: String, val counts: IntArray)
        val found = LinkedHashMap<String, Folder>()
        val kinds = listOf("photo", "video", "audio")
        for (volume in volumes()) {
            for (source in sources(volume, visual, audio)) {
                val columns = listOfNotNull(relativeColumn(), MediaStore.MediaColumns.DATA).toTypedArray()
                activity.contentResolver.query(source.uri, columns, null, null, null)?.use { c ->
                    val rel = relativeColumn()?.let { c.getColumnIndex(it) } ?: -1
                    val data = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                    while (c.moveToNext()) {
                        val (path, name) = folderOf(
                            if (rel >= 0) c.getString(rel) else null,
                            if (data >= 0) c.getString(data) else null,
                        )
                        if (path.isEmpty()) continue
                        val id = "$volume|$path"
                        val folder = found.getOrPut(id) { Folder(id, name, path, volume, IntArray(3)) }
                        folder.counts[kinds.indexOf(source.kind)]++
                    }
                }
            }
        }
        return found.values.map {
            mapOf(
                "id" to it.id,
                "name" to it.name,
                "path" to it.path,
                "volume" to it.volume,
                "removable" to removable(it.volume),
                "photos" to it.counts[0],
                "videos" to it.counts[1],
                "audio" to it.counts[2],
            )
        }
    }

    private fun items(call: MethodCall): List<Map<String, Any?>> {
        val wanted = call.argument<List<String>>("folders")?.toSet()
        val withRemovable = call.argument<Boolean>("removable") != false
        val limit = call.argument<Int>("limit") ?: 2000
        val visual = canRead(visual = true)
        val audio = canRead(visual = false)
        val out = ArrayList<Map<String, Any?>>()
        for (volume in volumes()) {
            if (!withRemovable && removable(volume)) continue
            for (source in sources(volume, visual, audio)) {
                val columns = listOfNotNull(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.MIME_TYPE,
                    MediaStore.MediaColumns.DATE_ADDED,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATA,
                    relativeColumn(),
                    if (source.kind == "photo") MediaStore.Images.Media.DATE_TAKEN else null,
                    if (source.kind != "photo" && Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.DURATION else null,
                ).toTypedArray()
                activity.contentResolver.query(
                    source.uri, columns, null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC",
                )?.use { c ->
                    val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameCol = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val mimeCol = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                    val addedCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                    val sizeCol = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val dataCol = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                    val relCol = relativeColumn()?.let { c.getColumnIndex(it) } ?: -1
                    val takenCol = c.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
                    val durationCol = if (Build.VERSION.SDK_INT >= 29) c.getColumnIndex(MediaStore.MediaColumns.DURATION) else -1
                    var taken = 0
                    while (c.moveToNext() && taken < limit) {
                        val (path, folderName) = folderOf(
                            if (relCol >= 0) c.getString(relCol) else null,
                            if (dataCol >= 0) c.getString(dataCol) else null,
                        )
                        val folderId = "$volume|$path"
                        if (wanted != null && folderId !in wanted) continue
                        val uri = ContentUris.withAppendedId(source.uri, c.getLong(idCol))
                        val takenAt = if (takenCol >= 0 && !c.isNull(takenCol)) {
                            c.getLong(takenCol)
                        } else {
                            (if (addedCol >= 0) c.getLong(addedCol) else 0L) * 1000
                        }
                        out += mapOf(
                            "id" to uri.toString(),
                            "name" to (if (nameCol >= 0) c.getString(nameCol) else null),
                            "mime" to (if (mimeCol >= 0) c.getString(mimeCol) else null),
                            "kind" to source.kind,
                            "takenAt" to takenAt,
                            "size" to (if (sizeCol >= 0) c.getLong(sizeCol) else 0L),
                            "duration" to (if (durationCol >= 0) c.getLong(durationCol) else 0L),
                            "folder" to folderId,
                            "folderName" to folderName,
                            "removable" to removable(volume),
                        )
                        taken++
                    }
                }
            }
        }
        out.sortByDescending { it["takenAt"] as Long }
        return if (out.size > limit) out.subList(0, limit) else out
    }

    private fun thumbnail(uri: Uri, size: Int): ByteArray? {
        val bitmap: Bitmap? = if (Build.VERSION.SDK_INT >= 29) {
            try {
                activity.contentResolver.loadThumbnail(uri, Size(size, size), null)
            } catch (e: Exception) {
                null
            }
        } else {
            val id = ContentUris.parseId(uri)
            if (uri.toString().contains("/video/")) {
                MediaStore.Video.Thumbnails.getThumbnail(
                    activity.contentResolver, id, MediaStore.Video.Thumbnails.MINI_KIND, null,
                )
            } else {
                MediaStore.Images.Thumbnails.getThumbnail(
                    activity.contentResolver, id, MediaStore.Images.Thumbnails.MINI_KIND, null,
                )?.let { ThumbnailUtils.extractThumbnail(it, size, size) }
            }
        }
        bitmap ?: return null
        return ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it)
            it.toByteArray()
        }
    }

    /**
     * [count] stills spread through a video (at 1/(count+1), 2/(count+1)...
     * of its length), each at most [size] pixels wide, as JPEG: what the
     * Camera's sensitive check looks at instead of the whole video (the
     * user asked, 2026-10-10). Read in place, nothing copied.
     */
    private fun frames(uri: Uri, count: Int, size: Int): List<ByteArray> {
        val retriever = android.media.MediaMetadataRetriever()
        try {
            retriever.setDataSource(activity, uri)
            val lengthMs = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_DURATION,
            )?.toLongOrNull() ?: 0L
            val out = ArrayList<ByteArray>()
            for (i in 1..count) {
                val atUs = lengthMs * 1000 * i / (count + 1)
                val option = android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                val frame = if (Build.VERSION.SDK_INT >= 27) {
                    retriever.getScaledFrameAtTime(atUs, option, size, size)
                } else {
                    retriever.getFrameAtTime(atUs, option)?.let {
                        val h = (it.height.toLong() * size / maxOf(1, it.width)).toInt().coerceAtLeast(1)
                        Bitmap.createScaledBitmap(it, size, h, true)
                    }
                } ?: continue
                out += ByteArrayOutputStream().use {
                    frame.compress(Bitmap.CompressFormat.JPEG, 80, it)
                    it.toByteArray()
                }
            }
            return out
        } finally {
            retriever.release()
        }
    }

    private fun copy(uri: Uri, name: String): String {
        val dir = File(activity.cacheDir, "media_library").apply { mkdirs() }
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val target = File(dir, "${uri.lastPathSegment ?: System.nanoTime()}_$safe")
        if (!target.exists() || target.length() == 0L) {
            activity.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { input.copyTo(it) }
            } ?: throw IllegalStateException("cannot open $uri")
        }
        return target.path
    }

    companion object {
        const val CHANNEL = "trustedmutuals/media_library"
    }
}
