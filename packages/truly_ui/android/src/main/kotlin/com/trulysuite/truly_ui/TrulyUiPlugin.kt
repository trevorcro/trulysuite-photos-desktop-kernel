package com.trulysuite.truly_ui

import android.app.Activity
import android.content.Intent
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry

/**
 * Which app opened this one (the user asked, 2026-12-09: the top bar's back
 * does Android's back only "if a truly suite app launched another truly
 * suite app"):
 *
 *   trulysuite/ui  `openedBy` -> the package of the app that last opened
 *                  this one (Activity.getReferrer), or null;
 *                  `ownPackage` -> this app's own package.
 *
 * The referrer is read when the activity starts and again in each new
 * intent: Android puts a new intent's referrer on the activity only while
 * onNewIntent runs, then puts the old one back. No permission.
 */
class TrulyUiPlugin : FlutterPlugin, ActivityAware, PluginRegistry.NewIntentListener {
    private var channel: MethodChannel? = null
    private var binding: ActivityPluginBinding? = null
    private var openedBy: String? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        val own = engine.applicationContext.packageName
        channel = MethodChannel(engine.binaryMessenger, CHANNEL).apply {
            setMethodCallHandler { call, result ->
                when (call.method) {
                    "openedBy" -> result.success(openedBy)
                    "ownPackage" -> result.success(own)
                    "insertCalendarEvent" -> result.success(insertCalendarEvent(call.arguments as? Map<*, *>))
                    else -> result.notImplemented()
                }
            }
        }
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addOnNewIntentListener(this)
        openedBy = referrerOf(binding.activity)
    }

    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addOnNewIntentListener(this)
    }

    override fun onDetachedFromActivity() {
        binding?.removeOnNewIntentListener(this)
        binding = null
    }

    override fun onNewIntent(intent: Intent): Boolean {
        binding?.activity?.let { openedBy = referrerOf(it) }
        return false
    }

    /**
     * The phone's own calendar app opened on its "new event" screen, filled
     * in (the user, 2026-12-21: "an insert into phones calendar option"):
     * ACTION_INSERT on CalendarContract.Events, no calendar permission (the
     * calendar app saves it, after the person taps Save). Answers false when
     * no app takes it.
     */
    private fun insertCalendarEvent(args: Map<*, *>?): Boolean {
        val activity = binding?.activity ?: return false
        if (args == null) return false
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = android.provider.CalendarContract.Events.CONTENT_URI
            (args["title"] as? String)?.let {
                putExtra(android.provider.CalendarContract.Events.TITLE, it)
            }
            (args["notes"] as? String)?.let {
                putExtra(android.provider.CalendarContract.Events.DESCRIPTION, it)
            }
            (args["place"] as? String)?.let {
                putExtra(android.provider.CalendarContract.Events.EVENT_LOCATION, it)
            }
            (args["start"] as? Number)?.let {
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, it.toLong())
            }
            (args["end"] as? Number)?.let {
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, it.toLong())
            }
            if (args["allDay"] == true) {
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_ALL_DAY, true)
            }
            (args["rrule"] as? String)?.let {
                putExtra(android.provider.CalendarContract.Events.RRULE, it)
            }
        }
        return try {
            activity.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun referrerOf(activity: Activity): String? = try {
        activity.referrer?.takeIf { it.scheme == "android-app" }?.host
    } catch (e: Exception) {
        null
    }

    companion object {
        const val CHANNEL = "trulysuite/ui"
    }
}
