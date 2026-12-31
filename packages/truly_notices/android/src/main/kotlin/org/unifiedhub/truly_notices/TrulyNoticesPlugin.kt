package org.unifiedhub.truly_notices

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The notices every Truly app shows until dismissed (the user asked,
 * 2026-10-22: a text sent automatically is never behind the scenes). This
 * app's own notices: its truly_telephony AutoReplies inserts a row here
 * (content://<package>.trulynotices/notices: text, from_app, at) after a
 * text it sent for one of our apps. Only apps signed with our key may read
 * or dismiss (com.trulysuite.permission.TRULY_NOTICES, the manifest's).
 *
 * Rows: _id, at (ms), text, from_app. A query answers those not yet
 * dismissed; an update of a row's "dismissed" to 1, or a delete, dismisses
 * it. Kept in this app's own preferences, the last [KEEP].
 */
class TrulyNoticesProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cursor = MatrixCursor(arrayOf("_id", "at", "text", "from_app"))
        val context = context ?: return cursor
        for (n in Notices.open(context)) {
            cursor.addRow(arrayOf(n.optLong("id"), n.optLong("at"), n.optString("text"), n.optString("from_app")))
        }
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        val context = context ?: return null
        val text = values?.getAsString("text")?.trim().orEmpty()
        if (text.isEmpty()) return null
        val id = Notices.add(
            context,
            text,
            values?.getAsString("from_app").orEmpty(),
            values?.getAsLong("at") ?: System.currentTimeMillis(),
        )
        return Uri.withAppendedPath(uri, id.toString())
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        val id = uri.lastPathSegment?.toLongOrNull() ?: return 0
        if (values?.getAsInteger("dismissed") != 1) return 0
        return if (Notices.dismiss(context ?: return 0, id)) 1 else 0
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        val id = uri.lastPathSegment?.toLongOrNull() ?: return 0
        return if (Notices.dismiss(context ?: return 0, id)) 1 else 0
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.dir/vnd.trulysuite.notice"
}

/** This app's notices, kept in its own preferences. */
object Notices {
    private const val PREFS = "truly_notices"
    private const val LIST = "notices"
    private const val KEEP = 50

    @Synchronized
    private fun all(context: Context): JSONArray = try {
        JSONArray(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(LIST, "[]"))
    } catch (e: Exception) {
        JSONArray()
    }

    @Synchronized
    private fun save(context: Context, list: JSONArray) {
        val kept = JSONArray()
        for (i in maxOf(0, list.length() - KEEP) until list.length()) kept.put(list.get(i))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(LIST, kept.toString()).apply()
    }

    @Synchronized
    fun add(context: Context, text: String, fromApp: String, at: Long): Long {
        val list = all(context)
        val id = System.currentTimeMillis() * 10 + (list.length() % 10)
        list.put(JSONObject().put("id", id).put("at", at).put("text", text).put("from_app", fromApp).put("dismissed", false))
        save(context, list)
        return id
    }

    @Synchronized
    fun open(context: Context): List<JSONObject> {
        val list = all(context)
        return (0 until list.length()).mapNotNull { list.optJSONObject(it) }.filter { !it.optBoolean("dismissed") }
    }

    @Synchronized
    fun dismiss(context: Context, id: Long): Boolean {
        val list = all(context)
        var found = false
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (o.optLong("id") == id && !o.optBoolean("dismissed")) {
                o.put("dismissed", true)
                found = true
            }
        }
        if (found) save(context, list)
        return found
    }
}

/**
 * Channel `trulysuite/notices`:
 *   `open` -> every installed Truly app's notices not yet dismissed, this
 *   app's too: [{app (package), id, at, text, fromApp}], oldest first;
 *   `dismiss` {app, id} -> dismissed in the app it came from (true when it was).
 */
class TrulyNoticesPlugin : FlutterPlugin {
    private var channel: MethodChannel? = null
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        val context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "trulysuite/notices").also {
            it.setMethodCallHandler { call, result ->
                when (call.method) {
                    "open" -> io.execute {
                        val all = open(context)
                        main.post { result.success(all) }
                    }
                    "dismiss" -> {
                        val app = call.argument<String>("app").orEmpty()
                        val id = (call.argument<Number>("id") ?: 0).toLong()
                        io.execute {
                            val done = dismiss(context, app, id)
                            main.post { result.success(done) }
                        }
                    }
                    else -> result.notImplemented()
                }
            }
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
    }

    private fun open(context: Context): List<Map<String, Any?>> {
        val out = mutableListOf<Map<String, Any?>>()
        for (app in (APPS + context.packageName).distinct()) {
            try {
                context.contentResolver.query(uriOf(app), null, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        out.add(
                            mapOf(
                                "app" to app,
                                "id" to c.getLong(0),
                                "at" to c.getLong(1),
                                "text" to c.getString(2),
                                "fromApp" to c.getString(3),
                            ),
                        )
                    }
                }
            } catch (e: Exception) {
                // Not installed, without truly_notices, or not ours.
                if (e !is SecurityException && e !is IllegalArgumentException) Log.w(TAG, "$app: $e")
            }
        }
        return out.sortedBy { it["at"] as Long }
    }

    private fun dismiss(context: Context, app: String, id: Long): Boolean = try {
        val values = ContentValues().apply { put("dismissed", 1) }
        context.contentResolver.update(Uri.withAppendedPath(uriOf(app), id.toString()), values, null, null) > 0
    } catch (e: Exception) {
        Log.w(TAG, "dismiss $app: $e")
        false
    }

    companion object {
        private const val TAG = "TrulyNotices"

        /** Every Truly app that may have notices (its manifest's queries name them too). */
        val APPS = listOf(
            "com.trulysuite.sms",
            "com.trulysuite.spamblocker",
            "com.trulysuite.hub",
            "com.trulysuite.phone",
            "com.trulysuite.camera",
            "com.trulysuite.cameralegacy",
            "com.trulysuite.mediaplayer",
            "com.trulysuite.homescreen",
            "org.unifiedhub.android",
        )

        fun uriOf(app: String): Uri = Uri.parse("content://$app.trulynotices/notices")
    }
}
