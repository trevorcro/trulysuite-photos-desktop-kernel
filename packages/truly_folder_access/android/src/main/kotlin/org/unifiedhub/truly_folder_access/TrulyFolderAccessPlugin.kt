package org.unifiedhub.truly_folder_access

import android.annotation.TargetApi
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Point
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Folders the user chose in Android's folder chooser, and everything done
 * in them (2026-12-13; the chooser, the grant and the reading moved here
 * from truly_folder_media, so Truly Suite Files' folders from other apps
 * and the chat tray's screenshots share one copy). ACTION_OPEN_DOCUMENT_TREE
 * hands back a grant on that one folder, kept across restarts with
 * takePersistableUriPermission (read, and write when asked); everything is
 * done through the Storage Access Framework (DocumentsContract), which
 * needs no manifest permission. A cloud app that offers folders there
 * (OneDrive, Dropbox, Nextcloud...) does the network itself.
 *
 * trulysuite/folder_access:
 *   pick {initial: [relative paths], write}  the chooser, opened at the first
 *                                           initial folder there; {uri, name,
 *                                           write} or null
 *                                           (+ where, the folder in words:
 *                                           "Documents/Work")
 *   saveAs {path, name, mime}               Android's own "save as" screen for
 *                                           one file (any folder, a cloud app, an
 *                                           SD card): {uri, where} once written,
 *                                           null when backed out of
 *   lostPick                                what pick would have answered when
 *                                           the app was closed behind the
 *                                           chooser; once, else null
 *   persisted                               [{uri, read, write}] still granted
 *                                           and still there
 *   release {uri}                           the grant given back
 *   children {tree, parent?}                a folder's documents (the tree's
 *                                           own folder when no parent id)
 *   document {tree, id?}                    one document (the tree's folder)
 *   thumbnail {uri, size}                   JPEG bytes, or null
 *   videoLength {uri}                       milliseconds, or null
 *   copyOut {uri, to}                       the document copied to a file path
 *   cacheCopy {uri, name, folder}           a copy in the cache's folder (a day)
 *   copyIn {tree, parent, path, name, mime, replace}
 *                                           a file copied in (replace: one of
 *                                           that name written over); the new
 *                                           document
 *   createFolder {tree, parent, name}       a new folder; the new document
 *   rename {uri, name}                      the renamed document's uri
 *   delete {uri}                            true when deleted
 *   read {uri}                              the document's bytes (small files)
 *   installedAt                             when this app was installed (ms),
 *                                           to tell a reinstall from a choice
 *                                           Android's backup put back
 * Moves and copies inside the phone (2026-12-22, the user: "MOVING SHOULD
 * OCCUR ENTIRELY WITHIN THE PHONE AND BE VERY FAST. COPY SHOULD OCCUR
 * ENTIRELY WITHIN THE PHONE"): no byte ever goes through Dart.
 *   move {tree, id, fromParent, toParent, toTree?}
 *                                           DocumentsContract.moveDocument (the
 *                                           provider moves it, no copy); the
 *                                           moved document in toTree (else
 *                                           tree), or null when the provider
 *                                           does not move it (FLAG_SUPPORTS_MOVE)
 *   copy {tree, id, toParent, toTree?}      DocumentsContract.copyDocument (the
 *                                           provider copies it); the copy, or
 *                                           null when it does not
 *                                           (FLAG_SUPPORTS_COPY)
 *   copyTree {job, tree, id, toTree, toParent, name}
 *                                           a file or a whole folder copied here
 *                                           in Kotlin on its own thread, stream
 *                                           to stream with a 1 MB buffer;
 *                                           copyProgress {job, bytes, bytesTotal,
 *                                           files, filesTotal, name} sent to Dart
 *                                           at most 4 a second; the copy's
 *                                           document when done
 *   cancelCopy {job}                        copyTree job stopped (its half-written
 *                                           file deleted; it fails "cancelled")
 *   publicMove {uri, path}                  a public file moved to another public
 *                                           folder by its RELATIVE_PATH (no copy)
 * A document is {id, uri, name, mime, modified, size, folder, canWrite,
 * canDelete, canRename, canAdd, canMove, canCopy, path}; path is the file's own path where
 * it is in the phone's own storage (null elsewhere: a cloud app, an SD
 * card), which this app may or may not be let read.
 *
 * Public folders (2026-12-19, the user: an app's own files must outlive an
 * uninstall): a folder in the phone's shared storage given by its path
 * there ("Documents/TrulySuite/Sound Recorder", "Download/TrulySuite"),
 * written through MediaStore, which needs no permission on Android 10+.
 * Without a permission an app sees there only the files it put there
 * itself since it was installed: after a reinstall the folder is found
 * again by choosing it in the folder chooser (pick).
 *   publicEnsure {path, note?, noteName?}   true when the folder is there (made,
 *                                           by putting the note file in it,
 *                                           when it was not)
 *   publicList {path}                       this app's own files there
 *   publicCopyIn {path, from, name, mime, replace}
 *                                           a file copied in (Download, Documents:
 *                                           anything; Music and the other audio
 *                                           folders: sound; Pictures, DCIM,
 *                                           Movies: pictures and videos); the
 *                                           new document, named as Android
 *                                           named it ("a (1).m4a" beside "a.m4a")
 *   publicRename {uri, name}                the renamed document
 *   publicDelete {uri}                      true when deleted
 * Android 9 and older: written as plain files, which needs the app's
 * storage permission (old phones only).
 */
class TrulyFolderAccessPlugin :
    FlutterPlugin,
    ActivityAware,
    PluginRegistry.ActivityResultListener {

    companion object {
        private const val CHANNEL = "trulysuite/folder_access"
        private const val CODE = 7452
        private const val SAVE_CODE = 7453
        private const val STORAGE = "com.android.externalstorage.documents"
        private const val DOWNLOADS = "com.android.providers.downloads.documents"
        private val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_SIZE,
            Document.COLUMN_FLAGS,
        )
    }

    private var channel: MethodChannel? = null
    private var context: Context? = null
    private var binding: ActivityPluginBinding? = null
    private var pending: MethodChannel.Result? = null
    private var pendingWrite = false

    /**
     * A folder chosen when no call waits for it: Android closed the app
     * behind the chooser (a phone short of memory) and started it again to
     * hand the answer over. Kept for lostPick (the user, 2026-12-30: "after
     * selecting use this folder it goes to main screen ... then back to the
     * use this folder screen").
     */
    private var lost: Map<String, Any>? = null

    /** The file and call waiting on the "save as" screen. */
    private var pendingSave: Pair<File, MethodChannel.Result>? = null
    private val io = Executors.newFixedThreadPool(2)

    /** copyTree's jobs, each on its own thread, so a long copy never holds up io. */
    private val copies = Executors.newCachedThreadPool()

    /** copyTree jobs asked to stop. */
    private val stopped: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val main = Handler(Looper.getMainLooper())

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        context = engine.applicationContext
        channel = MethodChannel(engine.binaryMessenger, CHANNEL).also {
            it.setMethodCallHandler { call, result -> handle(call, result) }
        }
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
        context = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addActivityResultListener(this)
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) =
        onAttachedToActivity(binding)

    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    override fun onDetachedFromActivity() {
        binding?.removeActivityResultListener(this)
        binding = null
    }

    private fun uriArg(call: MethodCall, name: String = "uri"): Uri =
        Uri.parse(call.argument<String>(name) ?: throw IllegalArgumentException("no $name"))

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        val ctx = context ?: return result.error("folder_access", "no context", null)
        when (call.method) {
            "lostPick" -> {
                result.success(lost)
                lost = null
            }
            "pick" -> pick(
                call.argument<List<String>>("initial") ?: emptyList(),
                call.argument<Boolean>("write") ?: false,
                result,
            )
            "saveAs" -> saveAs(
                File(call.argument<String>("path") ?: return result.error("folder_access", "no path", null)),
                call.argument<String>("name") ?: "file",
                call.argument<String>("mime") ?: "application/octet-stream",
                result,
            )
            "persisted" -> background(result) { persisted(ctx) }
            "release" -> {
                val uri = uriArg(call)
                for (flag in listOf(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )) {
                    try {
                        ctx.contentResolver.releasePersistableUriPermission(uri, flag)
                        break
                    } catch (e: Exception) {
                    }
                }
                result.success(true)
            }
            "children" -> background(result) {
                val tree = uriArg(call, "tree")
                children(ctx, tree, call.argument<String>("parent") ?: DocumentsContract.getTreeDocumentId(tree))
            }
            "document" -> background(result) {
                val tree = uriArg(call, "tree")
                document(ctx, tree, call.argument<String>("id") ?: DocumentsContract.getTreeDocumentId(tree))
            }
            "thumbnail" -> background(result) { thumbnail(ctx, uriArg(call), call.argument<Int>("size") ?: 192) }
            "videoLength" -> background(result) { videoLength(ctx, uriArg(call)) }
            "copyOut" -> background(result) {
                copyOut(ctx, uriArg(call), File(call.argument<String>("to") ?: throw IllegalArgumentException("no to")))
            }
            "cacheCopy" -> background(result) {
                cacheCopy(ctx, uriArg(call), call.argument<String>("name") ?: "file", call.argument<String>("folder") ?: "folder_access")
            }
            "copyIn" -> background(result) {
                val tree = uriArg(call, "tree")
                copyIn(
                    ctx, tree, call.argument<String>("parent") ?: DocumentsContract.getTreeDocumentId(tree),
                    File(call.argument<String>("path") ?: throw IllegalArgumentException("no path")),
                    call.argument<String>("name") ?: "file",
                    call.argument<String>("mime") ?: "application/octet-stream",
                    call.argument<Boolean>("replace") ?: false,
                )
            }
            "read" -> background(result) {
                ctx.contentResolver.openInputStream(uriArg(call))?.use { it.readBytes() }
                    ?: throw IllegalStateException("cannot read")
            }
            "installedAt" -> result.success(
                try {
                    ctx.packageManager.getPackageInfo(ctx.packageName, 0).firstInstallTime
                } catch (e: Exception) {
                    0L
                },
            )
            "publicEnsure" -> background(result) {
                publicEnsure(ctx, relativeArg(call), call.argument<String>("note"), call.argument<String>("noteName"))
            }
            "publicList" -> background(result) { publicList(ctx, relativeArg(call)) }
            "publicCopyIn" -> background(result) {
                publicCopyIn(
                    ctx, relativeArg(call),
                    File(call.argument<String>("from") ?: throw IllegalArgumentException("no from")),
                    call.argument<String>("name") ?: "file",
                    call.argument<String>("mime") ?: "application/octet-stream",
                    call.argument<Boolean>("replace") ?: false,
                )
            }
            "publicRename" -> background(result) {
                publicRename(ctx, uriArg(call), call.argument<String>("name") ?: throw IllegalArgumentException("no name"))
            }
            "publicDelete" -> background(result) {
                val uri = uriArg(call)
                if (uri.scheme == "file") File(uri.path ?: "").delete()
                else ctx.contentResolver.delete(uri, null, null) > 0
            }
            "createFolder" -> background(result) {
                val tree = uriArg(call, "tree")
                createFolder(ctx, tree, call.argument<String>("parent") ?: DocumentsContract.getTreeDocumentId(tree), call.argument<String>("name") ?: "New folder")
            }
            "rename" -> background(result) {
                DocumentsContract.renameDocument(ctx.contentResolver, uriArg(call), call.argument<String>("name") ?: throw IllegalArgumentException("no name"))?.toString()
            }
            "delete" -> background(result) { DocumentsContract.deleteDocument(ctx.contentResolver, uriArg(call)) }
            "move" -> background(result) {
                val tree = uriArg(call, "tree")
                val toTree = call.argument<String>("toTree")?.let { Uri.parse(it) } ?: tree
                move(
                    ctx, tree, toTree,
                    call.argument<String>("id") ?: throw IllegalArgumentException("no id"),
                    call.argument<String>("fromParent") ?: throw IllegalArgumentException("no fromParent"),
                    call.argument<String>("toParent") ?: throw IllegalArgumentException("no toParent"),
                )
            }
            "copy" -> background(result) {
                val tree = uriArg(call, "tree")
                val toTree = call.argument<String>("toTree")?.let { Uri.parse(it) } ?: tree
                providerCopy(
                    ctx, tree, toTree,
                    call.argument<String>("id") ?: throw IllegalArgumentException("no id"),
                    call.argument<String>("toParent") ?: throw IllegalArgumentException("no toParent"),
                )
            }
            "copyTree" -> copyTree(ctx, call, result)
            "cancelCopy" -> {
                call.argument<String>("job")?.let { stopped.add(it) }
                result.success(true)
            }
            "publicMove" -> background(result) { publicMove(ctx, uriArg(call), relativeArg(call)) }
            else -> result.notImplemented()
        }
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
                    { result.error("folder_access", it.message ?: it.javaClass.simpleName, null) },
                )
            }
        }
    }

    // ----------------------------------------------------------------- grant

    private fun pick(initial: List<String>, write: Boolean, result: MethodChannel.Result) {
        val activity: Activity = binding?.activity ?: return result.success(null)
        if (pending != null) return result.success(null)
        var flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        if (write) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(flags)
            val root = Environment.getExternalStorageDirectory()
            val folder = initial.firstOrNull { File(root, it).isDirectory } ?: initial.firstOrNull()
            if (folder != null && Build.VERSION.SDK_INT >= 26) {
                putExtra(
                    DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri(STORAGE, "primary:$folder"),
                )
            }
        }
        pending = result
        pendingWrite = write
        try {
            activity.startActivityForResult(intent, CODE)
        } catch (e: Exception) {
            pending = null
            result.success(null)
        }
    }

    private fun saveAs(source: File, name: String, mime: String, result: MethodChannel.Result) {
        val activity: Activity = binding?.activity
            ?: return result.error("folder_access", "no activity", null)
        if (pendingSave != null) return result.success(null)
        pendingSave = source to result
        try {
            activity.startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(mime)
                    .putExtra(Intent.EXTRA_TITLE, name),
                SAVE_CODE,
            )
        } catch (e: Exception) {
            pendingSave = null
            result.error("folder_access", e.message ?: e.javaClass.simpleName, null)
        }
    }

    private fun saved(resultCode: Int, data: Intent?) {
        val (source, result) = pendingSave ?: return
        pendingSave = null
        val uri = data?.data
        val ctx = context
        if (resultCode != Activity.RESULT_OK || uri == null || ctx == null) return result.success(null)
        background(result) {
            // Nothing is deleted when this fails: it may be a file of theirs
            // they chose to replace. "wt": a longer one leaves no tail.
            (ctx.contentResolver.openOutputStream(uri, "wt") ?: throw IllegalStateException("cannot write")).use { out ->
                source.inputStream().use { it.copyTo(out) }
            }
            mapOf("uri" to uri.toString(), "where" to whereOf(ctx, uri, DocumentsContract.getDocumentId(uri)))
        }
    }

    /**
     * Where a document is, in words to show: "Download/a.eml" in the phone's
     * own storage, "SD card/..." on a card; elsewhere the app that keeps it
     * and the name ("Drive/a.eml").
     */
    private fun whereOf(ctx: Context, uri: Uri, id: String): String {
        val path = id.substringAfter(':', "").trim('/')
        if (uri.authority == STORAGE) {
            val root = id.substringBefore(':')
            val place = when (root) {
                "primary" -> ""
                "home" -> "Documents"
                else -> "SD card"
            }
            return listOf(place, path).filter { it.isNotEmpty() }.joinToString("/")
                .ifEmpty { "the phone's storage" }
        }
        val name = nameAt(ctx, uri)
        val app = if (uri.authority == DOWNLOADS) "Download" else try {
            val provider = ctx.packageManager.resolveContentProvider(uri.authority ?: "", 0)
            provider?.loadLabel(ctx.packageManager)?.toString()
        } catch (e: Exception) {
            null
        }
        return listOfNotNull(app, name).joinToString("/").ifEmpty { "the place you chose" }
    }

    private fun nameAt(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0)?.takeIf { n -> n.isNotEmpty() } else null
        }
    } catch (e: Exception) {
        null
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode == SAVE_CODE) {
            saved(resultCode, data)
            return true
        }
        if (requestCode != CODE) return false
        val result = pending
        pending = null
        val tree = data?.data
        val ctx = context
        if (resultCode != Activity.RESULT_OK || tree == null || ctx == null) {
            result?.success(null)
            return true
        }
        // Nobody waiting: write is taken where the chooser gave it.
        val wantWrite = if (result == null) {
            data.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0
        } else {
            pendingWrite
        }
        // Write where asked and given; else read only (a provider may give
        // no write: the folder is then shown read-only).
        var write = false
        try {
            if (wantWrite) {
                ctx.contentResolver.takePersistableUriPermission(
                    tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                write = true
            }
        } catch (e: Exception) {
        }
        if (!write) {
            try {
                ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {
                result?.success(null)
                return true
            }
        }
        val id = DocumentsContract.getTreeDocumentId(tree)
        val chosen = mapOf(
            "uri" to tree.toString(),
            "name" to folderName(ctx, tree),
            "write" to write,
            "where" to whereOf(ctx, DocumentsContract.buildDocumentUriUsingTree(tree, id), id),
        )
        if (result == null) lost = chosen else result.success(chosen)
        return true
    }

    /** The folder's own name from its provider, else "Screenshots" for primary:Pictures/Screenshots. */
    private fun folderName(ctx: Context, tree: Uri): String {
        try {
            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            ctx.contentResolver.query(doc, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0)?.takeIf { n -> n.isNotEmpty() }?.let { n -> return n }
            }
        } catch (e: Exception) {
        }
        return try {
            DocumentsContract.getTreeDocumentId(tree).substringAfter(':').trimEnd('/')
                .substringAfterLast('/').ifEmpty { "Folder" }
        } catch (e: Exception) {
            "Folder"
        }
    }

    /** Granted trees whose folder can still be read (gone or revoked: left out). */
    private fun persisted(ctx: Context): List<Map<String, Any>> =
        ctx.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .filter { p ->
                try {
                    val tree = p.uri
                    val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                    ctx.contentResolver.query(doc, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)
                        ?.use { it.moveToFirst() } == true
                } catch (e: Exception) {
                    false
                }
            }
            .map { mapOf("uri" to it.uri.toString(), "read" to it.isReadPermission, "write" to it.isWritePermission) }

    // ------------------------------------------------------------------ read

    private fun row(tree: Uri, c: Cursor): Map<String, Any?> {
        val id = c.getString(0)
        val mime = c.getString(2) ?: "application/octet-stream"
        val flags = if (c.isNull(5)) 0 else c.getInt(5)
        return mapOf(
            "id" to id,
            "uri" to DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(),
            "name" to (c.getString(1) ?: "file"),
            "mime" to mime,
            "modified" to (if (c.isNull(3)) 0L else c.getLong(3)),
            "size" to (if (c.isNull(4)) 0L else c.getLong(4)),
            "folder" to (mime == Document.MIME_TYPE_DIR),
            "canWrite" to ((flags and Document.FLAG_SUPPORTS_WRITE) != 0),
            "canDelete" to ((flags and Document.FLAG_SUPPORTS_DELETE) != 0),
            "canRename" to ((flags and Document.FLAG_SUPPORTS_RENAME) != 0),
            "canAdd" to ((flags and Document.FLAG_DIR_SUPPORTS_CREATE) != 0),
            "canMove" to ((flags and Document.FLAG_SUPPORTS_MOVE) != 0),
            "canCopy" to ((flags and Document.FLAG_SUPPORTS_COPY) != 0),
            "path" to pathOf(tree, id),
        )
    }

    /** The file's own path when [id] is in the phone's own storage; else null. */
    private fun pathOf(tree: Uri, id: String): String? {
        if (tree.authority != STORAGE || !id.startsWith("primary:")) return null
        return File(Environment.getExternalStorageDirectory(), id.substringAfter(':')).absolutePath
    }

    /** The id of [parent]'s child called [name], or null. */
    private fun childNamed(ctx: Context, tree: Uri, parent: String, name: String): String? {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        ctx.contentResolver.query(uri, COLUMNS, null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name) return c.getString(0)
        }
        return null
    }

    private fun children(ctx: Context, tree: Uri, parent: String): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        ctx.contentResolver.query(uri, COLUMNS, null, null, null)?.use { c ->
            while (c.moveToNext()) out += row(tree, c)
        }
        return out
    }

    private fun document(ctx: Context, tree: Uri, id: String): Map<String, Any?>? {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        ctx.contentResolver.query(uri, COLUMNS, null, null, null)?.use { c ->
            if (c.moveToFirst()) return row(tree, c)
        }
        return null
    }

    private fun thumbnail(ctx: Context, uri: Uri, size: Int): ByteArray? {
        val provided: Bitmap? = try {
            DocumentsContract.getDocumentThumbnail(ctx.contentResolver, uri, Point(size, size), null)
        } catch (e: Exception) {
            null
        }
        val bitmap = provided ?: decodeSmall(ctx, uri, size) ?: return null
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    /** No thumbnail from the folder's provider: a photo decoded small, a video's frame. */
    private fun decodeSmall(ctx: Context, uri: Uri, size: Int): Bitmap? {
        val mime = try {
            ctx.contentResolver.getType(uri) ?: ""
        } catch (e: Exception) {
            ""
        }
        if (mime.startsWith("video/")) {
            val retriever = MediaMetadataRetriever()
            return try {
                retriever.setDataSource(ctx, uri)
                val frame = retriever.getFrameAtTime(0) ?: return null
                scaled(frame, size)
            } catch (e: Exception) {
                null
            } finally {
                retriever.release()
            }
        }
        if (!mime.startsWith("image/")) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= size && bounds.outHeight / (sample * 2) >= size) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                ?.let { scaled(it, size) }
        } catch (e: Exception) {
            null
        }
    }

    private fun scaled(bitmap: Bitmap, size: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= size * 2) return bitmap
        val f = size * 2f / longest
        val small = Bitmap.createScaledBitmap(bitmap, (bitmap.width * f).toInt().coerceAtLeast(1), (bitmap.height * f).toInt().coerceAtLeast(1), true)
        if (small != bitmap) bitmap.recycle()
        return small
    }

    private fun videoLength(ctx: Context, uri: Uri): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(ctx, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } catch (e: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    // ----------------------------------------------------------------- write

    private fun copyOut(ctx: Context, uri: Uri, to: File): String {
        to.parentFile?.mkdirs()
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            to.outputStream().use { input.copyTo(it) }
        } ?: throw IllegalStateException("cannot read $uri")
        return to.absolutePath
    }

    private fun cacheCopy(ctx: Context, uri: Uri, name: String, folder: String): String {
        val dir = File(ctx.cacheDir, folder.replace(Regex("[\\\\/:*?\"<>|.]"), "_")).apply { mkdirs() }
        // Copies made a day ago and more are not needed again.
        val dayAgo = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        dir.listFiles()?.forEach { if (it.lastModified() < dayAgo) it.delete() }
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "file" }
        return copyOut(ctx, uri, File(dir, "${System.currentTimeMillis()}_$safe"))
    }

    private fun copyIn(ctx: Context, tree: Uri, parent: String, from: File, name: String, mime: String, replace: Boolean): Map<String, Any?>? {
        if (replace) {
            val id = childNamed(ctx, tree, parent, name)
            if (id != null) {
                val doc = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                ctx.contentResolver.openOutputStream(doc, "wt")?.use { out ->
                    from.inputStream().use { it.copyTo(out) }
                } ?: throw IllegalStateException("cannot write $doc")
                return document(ctx, tree, id)
            }
        }
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, parent)
        val made = DocumentsContract.createDocument(ctx.contentResolver, folder, mime, name)
            ?: throw IllegalStateException("the folder made no file")
        try {
            ctx.contentResolver.openOutputStream(made, "w")?.use { out ->
                from.inputStream().use { it.copyTo(out) }
            } ?: throw IllegalStateException("cannot write $made")
        } catch (e: Exception) {
            try {
                DocumentsContract.deleteDocument(ctx.contentResolver, made)
            } catch (ignored: Exception) {
            }
            throw e
        }
        return document(ctx, tree, DocumentsContract.getDocumentId(made))
    }

    private fun createFolder(ctx: Context, tree: Uri, parent: String, name: String): Map<String, Any?>? {
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, parent)
        val made = DocumentsContract.createDocument(ctx.contentResolver, folder, Document.MIME_TYPE_DIR, name)
            ?: throw IllegalStateException("the folder made no folder")
        return document(ctx, tree, DocumentsContract.getDocumentId(made))
    }

    // ------------------------------------------- moves and copies, in place

    /** The provider's flags for [doc]; 0 when it says none. */
    private fun flagsOf(ctx: Context, doc: Uri): Int {
        ctx.contentResolver.query(doc, arrayOf(Document.COLUMN_FLAGS), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getInt(0)
        }
        return 0
    }

    /**
     * [id] moved by its provider from [fromParent] (in [tree]) into
     * [toParent] (in [toTree]): nothing copied. Null when the provider
     * does not move it; a failure throws.
     */
    private fun move(ctx: Context, tree: Uri, toTree: Uri, id: String, fromParent: String, toParent: String): Map<String, Any?>? {
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        if ((flagsOf(ctx, doc) and Document.FLAG_SUPPORTS_MOVE) == 0) return null
        val moved = try {
            DocumentsContract.moveDocument(
                ctx.contentResolver,
                doc,
                DocumentsContract.buildDocumentUriUsingTree(tree, fromParent),
                DocumentsContract.buildDocumentUriUsingTree(toTree, toParent),
            )
        } catch (e: UnsupportedOperationException) {
            null
        } ?: return null
        return document(ctx, toTree, DocumentsContract.getDocumentId(moved))
    }

    /**
     * [id] copied by its provider into [toParent] (in [toTree]), keeping
     * its name. Null when the provider does not copy it; a failure throws.
     */
    private fun providerCopy(ctx: Context, tree: Uri, toTree: Uri, id: String, toParent: String): Map<String, Any?>? {
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        if ((flagsOf(ctx, doc) and Document.FLAG_SUPPORTS_COPY) == 0) return null
        val made = try {
            DocumentsContract.copyDocument(
                ctx.contentResolver, doc, DocumentsContract.buildDocumentUriUsingTree(toTree, toParent),
            )
        } catch (e: UnsupportedOperationException) {
            null
        } ?: return null
        return document(ctx, toTree, DocumentsContract.getDocumentId(made))
    }

    /** How far one copyTree job has got. */
    private class Progress(val job: String) {
        var bytes = 0L
        var bytesTotal = 0L
        var files = 0
        var filesTotal = 0
        var name = ""
        var sentAt = 0L
    }

    /** copyProgress sent to Dart, at most 4 a second unless [now]. */
    private fun report(p: Progress, now: Boolean = false) {
        val at = System.currentTimeMillis()
        if (!now && at - p.sentAt < 250) return
        p.sentAt = at
        val m = mapOf(
            "job" to p.job,
            "bytes" to p.bytes,
            "bytesTotal" to p.bytesTotal,
            "files" to p.files,
            "filesTotal" to p.filesTotal,
            "name" to p.name,
        )
        main.post { channel?.invokeMethod("copyProgress", m) }
    }

    private fun checkGoing(p: Progress) {
        if (stopped.contains(p.job)) throw IllegalStateException("cancelled")
    }

    /** [parent]'s children as (id, name, mime, size). */
    private fun childRows(ctx: Context, tree: Uri, parent: String): List<Array<Any?>> {
        val out = ArrayList<Array<Any?>>()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        ctx.contentResolver.query(uri, COLUMNS, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                out += arrayOf<Any?>(
                    c.getString(0), c.getString(1) ?: "file",
                    c.getString(2) ?: "application/octet-stream",
                    if (c.isNull(4)) 0L else c.getLong(4),
                )
            }
        }
        return out
    }

    /** [id]'s (name, mime, size), or null when it is not there. */
    private fun docRow(ctx: Context, tree: Uri, id: String): Array<Any?>? {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        ctx.contentResolver.query(uri, COLUMNS, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                return arrayOf(
                    c.getString(1) ?: "file", c.getString(2) ?: "application/octet-stream",
                    if (c.isNull(4)) 0L else c.getLong(4),
                )
            }
        }
        return null
    }

    /** The files and bytes under [id] counted first, so progress has a total. */
    private fun count(ctx: Context, tree: Uri, id: String, mime: String, size: Long, p: Progress) {
        checkGoing(p)
        if (mime != Document.MIME_TYPE_DIR) {
            p.filesTotal++
            p.bytesTotal += size
            return
        }
        for (child in childRows(ctx, tree, id)) {
            count(ctx, tree, child[0] as String, child[2] as String, child[3] as Long, p)
        }
    }

    private fun copyTree(ctx: Context, call: MethodCall, result: MethodChannel.Result) {
        val job = call.argument<String>("job") ?: return result.error("folder_access", "no job", null)
        copies.execute {
            val answer = try {
                val tree = uriArg(call, "tree")
                val toTree = uriArg(call, "toTree")
                val id = call.argument<String>("id") ?: throw IllegalArgumentException("no id")
                val toParent = call.argument<String>("toParent") ?: DocumentsContract.getTreeDocumentId(toTree)
                val name = call.argument<String>("name") ?: "file"
                val row = docRow(ctx, tree, id) ?: throw IllegalStateException("not found: $id")
                val p = Progress(job)
                count(ctx, tree, id, row[1] as String, row[2] as Long, p)
                report(p, now = true)
                val made = copyOne(ctx, tree, id, row[1] as String, toTree, toParent, name, p)
                report(p, now = true)
                Result.success(made)
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                stopped.remove(job)
            }
            main.post {
                answer.fold(
                    { result.success(it) },
                    { result.error("folder_access", it.message ?: it.javaClass.simpleName, null) },
                )
            }
        }
    }

    /** The type a new file is given: its own when its name says the same, else bytes (no extension added). */
    private fun newFileMime(name: String, mime: String): String =
        if (mimeOf(name) == mime) mime else "application/octet-stream"

    /** [id] (a file or a folder with everything in it) copied into [toParent] as [name]; the copy. */
    private fun copyOne(
        ctx: Context, tree: Uri, id: String, mime: String,
        toTree: Uri, toParent: String, name: String, p: Progress,
    ): Map<String, Any?>? {
        checkGoing(p)
        val resolver = ctx.contentResolver
        val target = DocumentsContract.buildDocumentUriUsingTree(toTree, toParent)
        if (mime == Document.MIME_TYPE_DIR) {
            val made = DocumentsContract.createDocument(resolver, target, Document.MIME_TYPE_DIR, name)
                ?: throw IllegalStateException("the folder made no folder")
            val madeId = DocumentsContract.getDocumentId(made)
            for (child in childRows(ctx, tree, id)) {
                copyOne(ctx, tree, child[0] as String, child[2] as String, toTree, madeId, child[1] as String, p)
            }
            return document(ctx, toTree, madeId)
        }
        p.name = name
        report(p)
        val source = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        val made = DocumentsContract.createDocument(resolver, target, newFileMime(name, mime), name)
            ?: throw IllegalStateException("the folder made no file")
        try {
            val input = resolver.openInputStream(source) ?: throw IllegalStateException("cannot read $name")
            input.use {
                val output = resolver.openOutputStream(made, "w") ?: throw IllegalStateException("cannot write $name")
                output.use { out ->
                    val buffer = ByteArray(1 shl 20)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        p.bytes += n
                        checkGoing(p)
                        report(p)
                    }
                }
            }
        } catch (e: Exception) {
            // Nothing half-written is left.
            try {
                DocumentsContract.deleteDocument(resolver, made)
            } catch (ignored: Exception) {
            }
            throw e
        }
        p.files++
        report(p)
        return document(ctx, toTree, DocumentsContract.getDocumentId(made))
    }

    // -------------------------------------------------------- public folders

    /** "Documents/TrulySuite/Sound Recorder", tidied; refused when it climbs out. */
    private fun relativeArg(call: MethodCall): String {
        val rel = (call.argument<String>("path") ?: throw IllegalArgumentException("no path"))
            .replace('\\', '/').trim().trim('/')
        if (rel.isEmpty() || rel.split('/').any { it == ".." || it == "." }) {
            throw IllegalArgumentException("not a folder: $rel")
        }
        return rel
    }

    private fun publicDir(rel: String): File = File(Environment.getExternalStorageDirectory(), rel)

    /**
     * The MediaStore table a new file in [rel] goes into: MediaStore takes
     * any file only in Download (Downloads) and Documents (Files); sound
     * only in Music and the other audio folders; pictures and videos only
     * in Pictures, DCIM and Movies.
     */
    @TargetApi(Build.VERSION_CODES.Q)
    private fun collectionFor(rel: String, mime: String): Uri {
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        return when (rel.substringBefore('/')) {
            Environment.DIRECTORY_DOWNLOADS -> MediaStore.Downloads.getContentUri(volume)
            Environment.DIRECTORY_MUSIC, Environment.DIRECTORY_PODCASTS, Environment.DIRECTORY_RINGTONES,
            Environment.DIRECTORY_ALARMS, Environment.DIRECTORY_NOTIFICATIONS, "Recordings", "Audiobooks",
            -> MediaStore.Audio.Media.getContentUri(volume)
            Environment.DIRECTORY_MOVIES -> MediaStore.Video.Media.getContentUri(volume)
            Environment.DIRECTORY_PICTURES, Environment.DIRECTORY_DCIM ->
                if (mime.startsWith("video/")) MediaStore.Video.Media.getContentUri(volume)
                else MediaStore.Images.Media.getContentUri(volume)
            else -> MediaStore.Files.getContentUri(volume)
        }
    }

    private val publicColumns = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.MIME_TYPE,
        MediaStore.MediaColumns.DATE_MODIFIED,
        MediaStore.MediaColumns.SIZE,
    )

    /** A public file as a document: its own, so it can be written, renamed and deleted. */
    private fun publicRow(rel: String, uri: Uri, id: String, name: String, mime: String, modified: Long, size: Long) =
        mapOf<String, Any?>(
            "id" to id,
            "uri" to uri.toString(),
            "name" to name,
            "mime" to mime,
            "modified" to modified,
            "size" to size,
            "folder" to false,
            "canWrite" to true,
            "canDelete" to true,
            "canRename" to true,
            "canAdd" to false,
            "path" to File(publicDir(rel), name).absolutePath,
        )

    /** [uri]'s row read back, its size from the file itself (MediaStore's may lag). */
    private fun publicDocument(ctx: Context, rel: String, uri: Uri): Map<String, Any?>? {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: return null)
            if (!f.exists()) return null
            return publicRow(rel, uri, f.name, f.name, mimeOf(f.name), f.lastModified(), f.length())
        }
        ctx.contentResolver.query(uri, publicColumns, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return null
            val size = try {
                ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: c.getLong(4)
            } catch (e: Exception) {
                if (c.isNull(4)) 0L else c.getLong(4)
            }
            return publicRow(
                rel, uri, c.getLong(0).toString(), c.getString(1) ?: "file",
                c.getString(2) ?: "application/octet-stream",
                if (c.isNull(3)) 0L else c.getLong(3) * 1000L, size,
            )
        }
        return null
    }

    private fun mimeOf(name: String): String =
        android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

    /** This app's own file called [name] in [rel], or null. */
    @TargetApi(Build.VERSION_CODES.Q)
    private fun publicOwn(ctx: Context, rel: String, name: String): Uri? {
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        ctx.contentResolver.query(
            files, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
            arrayOf("$rel/", name), null,
        )?.use { c ->
            if (c.moveToFirst()) return android.content.ContentUris.withAppendedId(files, c.getLong(0))
        }
        return null
    }

    private fun publicEnsure(ctx: Context, rel: String, note: String?, noteName: String?): Boolean {
        val dir = publicDir(rel)
        if (dir.isDirectory) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return dir.mkdirs() || dir.isDirectory
        if (note == null) return false
        // MediaStore makes a folder only by putting a file in it.
        val temp = File(ctx.cacheDir, "folder_note.txt")
        temp.writeText(note)
        try {
            publicCopyIn(ctx, rel, temp, noteName ?: "About this folder.txt", "text/plain", true)
        } finally {
            temp.delete()
        }
        return dir.isDirectory || publicOwn(ctx, rel, noteName ?: "About this folder.txt") != null
    }

    private fun publicList(ctx: Context, rel: String): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            publicDir(rel).listFiles()?.filter { it.isFile }?.forEach { f ->
                out += publicRow(rel, Uri.fromFile(f), f.name, f.name, mimeOf(f.name), f.lastModified(), f.length())
            }
            return out
        }
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        ctx.contentResolver.query(
            files, publicColumns, "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf("$rel/"), null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                out += publicRow(
                    rel, android.content.ContentUris.withAppendedId(files, id), id.toString(),
                    c.getString(1) ?: "file", c.getString(2) ?: "application/octet-stream",
                    if (c.isNull(3)) 0L else c.getLong(3) * 1000L, if (c.isNull(4)) 0L else c.getLong(4),
                )
            }
        }
        return out
    }

    private fun publicCopyIn(ctx: Context, rel: String, from: File, name: String, mime: String, replace: Boolean): Map<String, Any?>? {
        if (!from.exists()) throw IllegalStateException("no file $from")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // Android 9 and older: a plain file (the app's storage permission).
            val dir = publicDir(rel)
            if (!dir.isDirectory && !dir.mkdirs()) throw IllegalStateException("cannot make $rel")
            var target = File(dir, name)
            if (!replace) {
                val dot = name.lastIndexOf('.')
                var n = 1
                while (target.exists()) {
                    target = File(dir, if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)")
                    n++
                }
            }
            from.copyTo(target, overwrite = true)
            return publicDocument(ctx, rel, Uri.fromFile(target))
        }
        val resolver = ctx.contentResolver
        if (replace) {
            val own = publicOwn(ctx, rel, name)
            if (own != null) {
                // Pending while written, so MediaStore reads it again after.
                resolver.update(own, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 1) }, null, null)
                resolver.openOutputStream(own, "wt")?.use { out ->
                    from.inputStream().use { it.copyTo(out) }
                } ?: throw IllegalStateException("cannot write $own")
                resolver.update(own, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                return publicDocument(ctx, rel, own)
            }
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$rel/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collectionFor(rel, mime), values)
            ?: throw IllegalStateException("MediaStore made no file in $rel")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                from.inputStream().use { it.copyTo(out) }
            } ?: throw IllegalStateException("cannot write $uri")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (ignored: Exception) {
            }
            throw e
        }
        return publicDocument(ctx, rel, uri)
    }

    private fun publicRename(ctx: Context, uri: Uri, name: String): Map<String, Any?>? {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: throw IllegalArgumentException("no path"))
            val to = File(f.parentFile, name)
            if (to.exists() || !f.renameTo(to)) throw IllegalStateException("cannot rename to $name")
            val rel = to.parentFile!!.absolutePath
                .removePrefix(Environment.getExternalStorageDirectory().absolutePath).trim('/')
            return publicDocument(ctx, rel, Uri.fromFile(to))
        }
        var rel = ""
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use {
            if (it.moveToFirst()) rel = (it.getString(0) ?: "").trim('/')
        }
        val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }
        if (ctx.contentResolver.update(uri, values, null, null) < 1) {
            throw IllegalStateException("cannot rename to $name")
        }
        return publicDocument(ctx, rel, uri)
    }

    /** A public file moved to the public folder [rel]: its RELATIVE_PATH changed, nothing copied. */
    private fun publicMove(ctx: Context, uri: Uri, rel: String): Map<String, Any?>? {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: throw IllegalArgumentException("no path"))
            val dir = publicDir(rel)
            if (!dir.isDirectory && !dir.mkdirs()) throw IllegalStateException("cannot make $rel")
            val to = File(dir, f.name)
            if (to.exists() || !f.renameTo(to)) throw IllegalStateException("cannot move to $rel")
            return publicDocument(ctx, rel, Uri.fromFile(to))
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw IllegalStateException("cannot move to $rel")
        val values = ContentValues().apply { put(MediaStore.MediaColumns.RELATIVE_PATH, "$rel/") }
        if (ctx.contentResolver.update(uri, values, null, null) < 1) {
            throw IllegalStateException("cannot move to $rel")
        }
        return publicDocument(ctx, rel, uri)
    }
}
