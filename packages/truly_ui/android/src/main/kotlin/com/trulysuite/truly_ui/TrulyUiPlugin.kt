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

    private fun referrerOf(activity: Activity): String? = try {
        activity.referrer?.takeIf { it.scheme == "android-app" }?.host
    } catch (e: Exception) {
        null
    }

    companion object {
        const val CHANNEL = "trulysuite/ui"
    }
}
