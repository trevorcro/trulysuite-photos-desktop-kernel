package org.unifiedhub.truly_camera

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.util.Log
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel

/**
 * One set of Camera settings for all our apps on the phone (the user asked,
 * 2026-10-10: Truly Suite and Truly Suite Camera, and any sibling that has
 * the Camera; lib/services/shared_camera_settings.dart). Each app keeps the
 * last settings it made or took, as JSON with when they were made
 * ([publish]); an app asks the others for theirs ([newest]) and takes the
 * newest.
 *
 * Each app answers through [SharedCameraSettingsProvider], which only apps
 * signed with the same key may read: the signature permission
 * org.unifiedhub.permission.SHARED_SIGN_IN, as for the sign-in
 * (All In One's SharedSignIn.kt). Kept in the app's own private preferences.
 */
object SharedCameraSettings {
    const val CHANNEL = "trustedmutuals/shared_camera_settings"
    private const val PREFS = "shared_camera_settings"
    private const val TAG = "SharedCameraSettings"

    /**
     * Every app of ours that may have the Camera, by package; each answers
     * at "<package>.camerasettings". All In One's SharedSignIn.packages,
     * and Truly Suite Camera (2026-10-21). The manifest's <queries> lists
     * the same, so Android 11 and later let this app see them.
     */
    val packages = listOf(
        "org.unifiedhub.android",
        "com.trulysuite.camera",
        "com.trulysuite.cameralegacy",
        "org.unifiedhub.android.chat",
        "org.unifiedhub.android.camera",
        "org.unifiedhub.android.contacts",
        "org.unifiedhub.android.email",
        "org.unifiedhub.android.friends",
        "org.unifiedhub.android.phone",
        "org.unifiedhub.android.sms",
        "org.unifiedhub.android.map",
        "org.unifiedhub.android.alarm",
        "org.unifiedhub.android.commandclient",
        "org.unifiedhub.android.storage",
    )

    fun register(app: Context, messenger: BinaryMessenger) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "publish" -> {
                    val at = (call.argument<Number>("at") ?: 0).toLong()
                    val json = call.argument<String>("json").orEmpty()
                    if (at > 0 && json.isNotEmpty()) {
                        prefs(app).edit().putLong("at", at).putString("json", json).apply()
                    }
                    result.success(null)
                }
                // Off the main thread: up to a dozen other apps are asked.
                "newest" -> Thread {
                    val found = newest(app)
                    android.os.Handler(android.os.Looper.getMainLooper()).post { result.success(found) }
                }.start()
                else -> result.notImplemented()
            }
        }
    }

    internal fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The newest settings another app of ours has, or null when none has any. */
    private fun newest(app: Context): Map<String, Any>? {
        var best: Map<String, Any>? = null
        var bestAt = 0L
        for (pkg in packages) {
            if (pkg == app.packageName) continue
            try {
                app.contentResolver.query(Uri.parse("content://$pkg.camerasettings"), null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val at = c.getLong(0)
                        val json = c.getString(1).orEmpty()
                        if (at > bestAt && json.isNotEmpty()) {
                            bestAt = at
                            best = mapOf("at" to at, "json" to json, "from" to pkg)
                        }
                    }
                }
            } catch (e: Exception) {
                // Not installed, too old to answer, or signed with another key.
                Log.d(TAG, "$pkg: ${e.javaClass.simpleName}")
            }
        }
        return best
    }
}

/** This app's Camera settings for our other apps (read-only; [SharedCameraSettings]). */
class SharedCameraSettingsProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cursor = MatrixCursor(arrayOf("at", "json"))
        val prefs = SharedCameraSettings.prefs(context ?: return cursor)
        val at = prefs.getLong("at", 0)
        val json = prefs.getString("json", null).orEmpty()
        if (at > 0 && json.isNotEmpty()) cursor.addRow(arrayOf<Any>(at, json))
        return cursor
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
