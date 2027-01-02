package com.trulysuite.truly_permissions

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.provider.Settings
import android.provider.Telephony
import android.telecom.CallScreeningService
import android.telecom.InCallService
import android.telecom.TelecomManager
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry

/**
 * The Permissions card's native side (truly_permissions, the user asked
 * 2026-10-27: every app's settings reach the Android settings for what it
 * uses):
 *
 *   trulysuite/permissions  `check` {kinds} -> {kind: {applies, granted,
 *                           partial}}: applies when the app's own merged
 *                           manifest has it (and this Android has it);
 *                           `open` {kind} -> that kind's own settings page
 *                           opened, false when none would open;
 *                           `appSettings` -> the app's App info page.
 *
 *                           `ask` {kind} -> Android's own dialog for a
 *                           runtime group the app declares, true when it
 *                           is all allowed (2026-11-14, for a Truly call's
 *                           Bluetooth headset: BLUETOOTH_CONNECT).
 *
 * It declares no permission: it checks, opens, and asks only for what the
 * app itself declares.
 */
class TrulyPermissionsPlugin : FlutterPlugin, ActivityAware {
    private var channel: MethodChannel? = null
    private var app: Context? = null
    private var activity: Activity? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        app = engine.applicationContext
        channel = MethodChannel(engine.binaryMessenger, CHANNEL).apply {
            setMethodCallHandler { call, result ->
                val context = activity ?: app
                if (context == null) {
                    result.success(null)
                    return@setMethodCallHandler
                }
                when (call.method) {
                    "check" -> {
                        val kinds = call.argument<List<String>>("kinds") ?: emptyList()
                        val declared = declared(context)
                        result.success(kinds.associateWith { check(context, it, declared) })
                    }
                    "open" -> result.success(open(context, call.argument<String>("kind") ?: ""))
                    // A Bluetooth headset, speaker, car or hearing aid
                    // connected for sound now: the audio manager's outputs,
                    // which need no permission (2026-11-16: Nearby devices
                    // asked for only when one is there to use).
                    "bluetoothAudio" -> result.success(bluetoothAudio(context))
                    "appSettings" -> result.success(appSettings(context))
                    // Android's own dialog for a runtime group: true when
                    // all of it is allowed after (or was already), false
                    // when refused or Android will not ask any more.
                    // The app's name as the launcher shows it (2026-12-21,
                    // TrulyPermissions.ensure's "Camera is off for <app>").
                    "appName" -> result.success(
                        try {
                            context.applicationInfo.loadLabel(context.packageManager).toString()
                        } catch (e: Exception) {
                            null
                        }
                    )
                    "ask" -> {
                        val kind = call.argument<String>("kind") ?: ""
                        pendingAsk?.success(false)
                        pendingAsk = result
                        if (!ask(context, kind)) {
                            pendingAsk = null
                            val state = check(context, kind, declared(context))
                            result.success(state["granted"] == true)
                        }
                    }
                    else -> result.notImplemented()
                }
            }
        }
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
        app = null
    }

    private var binding: ActivityPluginBinding? = null

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        attach(binding)
    }

    override fun onDetachedFromActivityForConfigChanges() {
        detach()
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        attach(binding)
    }

    override fun onDetachedFromActivity() {
        detach()
    }

    private fun attach(binding: ActivityPluginBinding) {
        this.binding = binding
        activity = binding.activity
        binding.addRequestPermissionsResultListener(askListener)
    }

    private fun detach() {
        binding?.removeRequestPermissionsResultListener(askListener)
        binding = null
        activity = null
        pendingAsk?.success(false)
        pendingAsk = null
    }

    // ------------------------------------------------------------- check

    /**
     * Asks for [kind]'s permissions this app declares and has not been given,
     * with Android's own dialog, while Android will still show it: never
     * asked before, or refused once (it then offers the rationale). False
     * when there is nothing to ask, no screen to ask on, or Android would
     * not show it any more; true once the dialog is up, its answer then
     * going to [pendingAsk] (2026-11-14: a Truly call asks for Nearby
     * devices, BLUETOOTH_CONNECT, so its sound can go to a headset).
     */
    private fun ask(context: Context, kind: String): Boolean {
        val activity = activity ?: return false
        val sdk = Build.VERSION.SDK_INT
        val declared = declared(context)
        val wanted = RUNTIME[kind].orEmpty()
            .filter { (name, sdks) -> sdk in sdks && name in declared }
            .map { it.first }
            .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isEmpty()) return false
        // The whole group is asked for, granted ones too: Android 12+
        // ignores ACCESS_FINE_LOCATION asked alone, so an approximate
        // location is made precise only by asking for both (2026-12-09).
        val request = RUNTIME[kind].orEmpty()
            .filter { (name, sdks) -> sdk in sdks && name in declared }
            .map { it.first }
        val asked = context.getSharedPreferences("truly_permissions", Context.MODE_PRIVATE)
        val before = asked.getBoolean("asked.$kind", false)
        val rationale = wanted.any { ActivityCompat.shouldShowRequestPermissionRationale(activity, it) }
        // Asked before with no rationale now: refused for good.
        if (before && !rationale) return false
        asked.edit().putBoolean("asked.$kind", true).apply()
        ActivityCompat.requestPermissions(activity, request.toTypedArray(), ASK_CODE)
        return true
    }

    /** The answer [ask]'s dialog owes, until Android gives it. */
    private var pendingAsk: MethodChannel.Result? = null

    private val askListener = PluginRegistry.RequestPermissionsResultListener { code, _, grants ->
        if (code != ASK_CODE) return@RequestPermissionsResultListener false
        pendingAsk?.success(grants.isNotEmpty() && grants.all { it == PackageManager.PERMISSION_GRANTED })
        pendingAsk = null
        true
    }

    /** The permissions the app's merged manifest asks for on this Android. */
    @Suppress("DEPRECATION")
    private fun declared(context: Context): Set<String> = try {
        val info: PackageInfo = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        info.requestedPermissions?.toSet() ?: emptySet()
    } catch (e: Exception) {
        emptySet()
    }

    private fun result(applies: Boolean, granted: Boolean = false, partial: Boolean = false) =
        mapOf("applies" to applies, "granted" to (applies && granted), "partial" to (applies && partial))

    private fun check(context: Context, kind: String, declared: Set<String>): Map<String, Boolean> {
        RUNTIME[kind]?.let { return runtime(context, kind, it, declared) }
        val sdk = Build.VERSION.SDK_INT
        val pkg = context.packageName
        return when (kind) {
            "notifications" -> result(
                POST_NOTIFICATIONS in declared,
                NotificationManagerCompat.from(context).areNotificationsEnabled(),
            )
            "notificationAccess" -> result(
                ownService(context, NOTIFICATION_LISTENER) != null,
                NotificationManagerCompat.getEnabledListenerPackages(context).contains(pkg),
            )
            "smsApp" -> result(
                ownReceiver(context, Telephony.Sms.Intents.SMS_DELIVER_ACTION),
                holdsRole(context, if (sdk >= 29) RoleManager.ROLE_SMS else null) {
                    Telephony.Sms.getDefaultSmsPackage(context) == pkg
                },
            )
            "phoneApp" -> result(
                ownService(context, InCallService.SERVICE_INTERFACE) != null,
                holdsRole(context, if (sdk >= 29) RoleManager.ROLE_DIALER else null) {
                    (context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager)
                        ?.defaultDialerPackage == pkg
                },
            )
            "homeApp" -> result(
                ownActivity(context, homeIntent()),
                context.packageManager
                    .resolveActivity(homeIntent(), PackageManager.MATCH_DEFAULT_ONLY)
                    ?.activityInfo?.packageName == pkg,
            )
            "callScreening" -> result(
                sdk >= 29 && ownService(context, CallScreeningService.SERVICE_INTERFACE) != null,
                holdsRole(context, if (sdk >= 29) RoleManager.ROLE_CALL_SCREENING else null) { false },
            )
            "accessibility" -> result(
                ownService(context, AccessibilityService.SERVICE_INTERFACE) != null,
                accessibilityOn(context),
            )
            "exactAlarms" -> result(
                sdk >= 31 && SCHEDULE_EXACT_ALARM in declared,
                sdk >= 31 && (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
                    .canScheduleExactAlarms(),
            )
            "fullScreen" -> result(
                sdk >= 34 && USE_FULL_SCREEN_INTENT in declared,
                sdk >= 34 && (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .canUseFullScreenIntent(),
            )
            "overlay" -> result(
                SYSTEM_ALERT_WINDOW in declared,
                Settings.canDrawOverlays(context),
            )
            "allFiles" -> result(
                sdk >= 30 && MANAGE_EXTERNAL_STORAGE in declared,
                sdk >= 30 && Environment.isExternalStorageManager(),
            )
            "usageAccess" -> result(
                PACKAGE_USAGE_STATS in declared,
                usageAllowed(context),
            )
            "doNotDisturb" -> result(
                ACCESS_NOTIFICATION_POLICY in declared,
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .isNotificationPolicyAccessGranted,
            )
            else -> result(false)
        }
    }

    /**
     * A runtime group: those of its permissions the app asks for on this
     * Android. All allowed: granted; some (photos picked one by one, an
     * approximate location): partial.
     */
    private fun runtime(context: Context, kind: String, group: List<Pair<String, IntRange>>, declared: Set<String>): Map<String, Boolean> {
        val sdk = Build.VERSION.SDK_INT
        val asked = group.filter { (name, sdks) -> name in declared && sdk in sdks }.map { it.first }
        if (asked.isEmpty()) return result(false)
        val allowed = asked.count {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        // Android 14's "Select photos": only those chosen.
        val selected = sdk >= 34 && READ_MEDIA_VISUAL_USER_SELECTED in declared &&
            asked.any { it == READ_MEDIA_IMAGES || it == READ_MEDIA_VIDEO } &&
            ContextCompat.checkSelfPermission(context, READ_MEDIA_VISUAL_USER_SELECTED) ==
            PackageManager.PERMISSION_GRANTED
        // 2026-12-21 (TrulyPermissions.ensure): never asked = undetermined
        // (Android's dialog would show); asked before and Android offers no
        // rationale = denied, "don't ask again": only App info turns it on.
        val everAsked = context
            .getSharedPreferences("truly_permissions", Context.MODE_PRIVATE)
            .getBoolean("asked.$kind", false)
        val missing = asked.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        val activity = context as? Activity
        val rationale = activity != null &&
            missing.any { ActivityCompat.shouldShowRequestPermissionRationale(activity, it) }
        val denied = allowed < asked.size && everAsked && activity != null && !rationale
        val undetermined = allowed < asked.size && !everAsked
        return when {
            allowed == asked.size -> result(true, granted = true)
            allowed > 0 || selected -> result(true, partial = true)
                .plus(mapOf("denied" to denied, "undetermined" to undetermined))
            else -> result(true)
                .plus(mapOf("denied" to denied, "undetermined" to undetermined))
        }
    }

    private fun homeIntent() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)

    /** The app's own service for [action] (after the manifests' merge). */
    private fun ownService(context: Context, action: String): ComponentName? = try {
        context.packageManager
            .queryIntentServices(Intent(action).setPackage(context.packageName), 0)
            .firstOrNull()?.serviceInfo?.let { ComponentName(it.packageName, it.name) }
    } catch (e: Exception) {
        null
    }

    private fun ownReceiver(context: Context, action: String): Boolean = try {
        context.packageManager
            .queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
            .isNotEmpty()
    } catch (e: Exception) {
        false
    }

    private fun ownActivity(context: Context, intent: Intent): Boolean = try {
        context.packageManager
            .queryIntentActivities(Intent(intent).setPackage(context.packageName), 0)
            .isNotEmpty()
    } catch (e: Exception) {
        false
    }

    /** [role] held (Android 10+), else what [before] says. */
    private fun holdsRole(context: Context, role: String?, before: () -> Boolean): Boolean = try {
        if (role != null && Build.VERSION.SDK_INT >= 29) {
            val roles = context.getSystemService(RoleManager::class.java)
            roles != null && roles.isRoleAvailable(role) && roles.isRoleHeld(role)
        } else {
            before()
        }
    } catch (e: Exception) {
        false
    }

    private fun accessibilityOn(context: Context): Boolean {
        val on = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return on.split(':').any { it.startsWith("${context.packageName}/") }
    }

    @Suppress("DEPRECATION")
    private fun usageAllowed(context: Context): Boolean = try {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        if (mode == AppOpsManager.MODE_DEFAULT) {
            ContextCompat.checkSelfPermission(context, PACKAGE_USAGE_STATS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            mode == AppOpsManager.MODE_ALLOWED
        }
    } catch (e: Exception) {
        false
    }

    // -------------------------------------------------------------- open

    private fun packageUri(context: Context) = Uri.parse("package:${context.packageName}")

    /** [intents] tried in turn: the first that opens. */
    private fun start(context: Context, vararg intents: Intent): Boolean {
        for (intent in intents) {
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return true
            } catch (e: Exception) {
                // The next, more general page.
            }
        }
        return false
    }

    /** Whether a Bluetooth sound output (headset, speaker, car, hearing aid) is connected. */
    private fun bluetoothAudio(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 23) return false
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            ?: return false
        val bluetooth = mutableSetOf(
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        )
        if (Build.VERSION.SDK_INT >= 28) bluetooth += android.media.AudioDeviceInfo.TYPE_HEARING_AID
        if (Build.VERSION.SDK_INT >= 31) {
            bluetooth += android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
            bluetooth += android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER
        }
        if (Build.VERSION.SDK_INT >= 33) bluetooth += android.media.AudioDeviceInfo.TYPE_BLE_BROADCAST
        return try {
            audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any { it.type in bluetooth }
        } catch (_: Exception) {
            false
        }
    }

    private fun appSettings(context: Context): Boolean = start(
        context,
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(context)),
        Intent(Settings.ACTION_SETTINGS),
    )

    /** Android's Default apps list (SMS, phone, caller ID & spam). */
    private fun defaultApps(context: Context): Boolean = start(
        context,
        Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
        Intent(Settings.ACTION_SETTINGS),
    )

    private fun open(context: Context, kind: String): Boolean {
        val sdk = Build.VERSION.SDK_INT
        val uri = packageUri(context)
        // A runtime permission: Android's own Allow / Don't allow asked
        // here (the user asked, 2026-11-01: "clicking photos and videos does
        // not go to that exact setting"; no app may open one permission's
        // page). Once Android will no longer ask (refused twice), App info,
        // whose Permissions page has its switch.
        if (RUNTIME.containsKey(kind)) return ask(context, kind) || appSettings(context)
        return when (kind) {
            "notifications" ->
                if (sdk >= 26) {
                    start(
                        context,
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                    ) || appSettings(context)
                } else {
                    appSettings(context)
                }
            "notificationAccess" -> {
                val listener = ownService(context, NOTIFICATION_LISTENER)
                val detail = if (sdk >= 30 && listener != null) {
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                        .putExtra(
                            Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                            listener.flattenToString(),
                        )
                } else {
                    null
                }
                start(
                    context,
                    *listOfNotNull(
                        detail,
                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                    ).toTypedArray(),
                )
            }
            "smsApp", "phoneApp", "callScreening" -> defaultApps(context)
            "homeApp" -> start(context, Intent(Settings.ACTION_HOME_SETTINGS), Intent(Settings.ACTION_SETTINGS))
            "accessibility" -> start(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            "exactAlarms" ->
                sdk >= 31 && start(context, Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, uri)) ||
                    appSettings(context)
            "fullScreen" ->
                sdk >= 34 && start(context, Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, uri)) ||
                    appSettings(context)
            "overlay" ->
                start(
                    context,
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri),
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
                ) || appSettings(context)
            "allFiles" ->
                sdk >= 30 && start(
                    context,
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, uri),
                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                ) || appSettings(context)
            "usageAccess" -> start(
                context,
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, uri),
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
            )
            "doNotDisturb" ->
                start(context, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) ||
                    appSettings(context)
            else -> appSettings(context)
        }
    }

    companion object {
        private const val CHANNEL = "trulysuite/permissions"
        private const val ASK_CODE = 4711

        private const val NOTIFICATION_LISTENER = "android.service.notification.NotificationListenerService"
        private const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
        private const val SCHEDULE_EXACT_ALARM = "android.permission.SCHEDULE_EXACT_ALARM"
        private const val USE_FULL_SCREEN_INTENT = "android.permission.USE_FULL_SCREEN_INTENT"
        private const val SYSTEM_ALERT_WINDOW = "android.permission.SYSTEM_ALERT_WINDOW"
        private const val MANAGE_EXTERNAL_STORAGE = "android.permission.MANAGE_EXTERNAL_STORAGE"
        private const val PACKAGE_USAGE_STATS = "android.permission.PACKAGE_USAGE_STATS"
        private const val ACCESS_NOTIFICATION_POLICY = "android.permission.ACCESS_NOTIFICATION_POLICY"
        private const val READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"
        private const val READ_MEDIA_VIDEO = "android.permission.READ_MEDIA_VIDEO"
        private const val READ_MEDIA_VISUAL_USER_SELECTED =
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"

        private val ANY = 0..Int.MAX_VALUE

        /**
         * Each runtime group's permissions, with the Androids each counts on
         * (READ_EXTERNAL_STORAGE until 12L, READ_MEDIA_* from 13...).
         */
        private val RUNTIME: Map<String, List<Pair<String, IntRange>>> = mapOf(
            "contacts" to listOf(
                "android.permission.READ_CONTACTS" to ANY,
                "android.permission.WRITE_CONTACTS" to ANY,
            ),
            "calendar" to listOf("android.permission.READ_CALENDAR" to ANY),
            "camera" to listOf("android.permission.CAMERA" to ANY),
            "microphone" to listOf("android.permission.RECORD_AUDIO" to ANY),
            "phone" to listOf(
                "android.permission.CALL_PHONE" to ANY,
                "android.permission.READ_PHONE_STATE" to ANY,
                "android.permission.READ_PHONE_NUMBERS" to 26..Int.MAX_VALUE,
                "android.permission.ANSWER_PHONE_CALLS" to 26..Int.MAX_VALUE,
            ),
            "callLog" to listOf(
                "android.permission.READ_CALL_LOG" to ANY,
                "android.permission.WRITE_CALL_LOG" to ANY,
            ),
            "sms" to listOf(
                "android.permission.READ_SMS" to ANY,
                "android.permission.SEND_SMS" to ANY,
                "android.permission.RECEIVE_SMS" to ANY,
                "android.permission.RECEIVE_MMS" to ANY,
                "android.permission.RECEIVE_WAP_PUSH" to ANY,
            ),
            "photos" to listOf(
                READ_MEDIA_IMAGES to 33..Int.MAX_VALUE,
                READ_MEDIA_VIDEO to 33..Int.MAX_VALUE,
                "android.permission.READ_EXTERNAL_STORAGE" to 0..32,
            ),
            "music" to listOf(
                "android.permission.READ_MEDIA_AUDIO" to 33..Int.MAX_VALUE,
                "android.permission.READ_EXTERNAL_STORAGE" to 0..32,
            ),
            "location" to listOf(
                "android.permission.ACCESS_FINE_LOCATION" to ANY,
                "android.permission.ACCESS_COARSE_LOCATION" to ANY,
            ),
            "locationAlways" to listOf(
                "android.permission.ACCESS_BACKGROUND_LOCATION" to 29..Int.MAX_VALUE,
            ),
            "nearby" to listOf(
                "android.permission.BLUETOOTH_CONNECT" to 31..Int.MAX_VALUE,
                "android.permission.BLUETOOTH_SCAN" to 31..Int.MAX_VALUE,
            ),
        )
    }
}
