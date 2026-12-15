package app.phonepilot.tools

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import app.phonepilot.service.ControlService
import app.phonepilot.service.NotificationAccess

/** What the owner has allowed, and where to change it. */
object Access {
    /** Needed for the local network since Android 17. */
    const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    fun has(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    fun notificationsAllowed(context: Context) = NotificationManagerCompat.from(context).areNotificationsEnabled()
    fun localNetwork(context: Context) = Build.VERSION.SDK_INT < 37 || has(context, LOCAL_NETWORK)
    fun bluetooth(context: Context) =
        Build.VERSION.SDK_INT < 31 || has(context, Manifest.permission.BLUETOOTH_CONNECT)
    fun control() = ControlService.instance != null
    fun readNotifications() = NotificationAccess.instance != null
    fun files() = Environment.isExternalStorageManager()
    fun hasTelephony(context: Context) =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
    fun ignoresBattery(context: Context) =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    fun unavailableTools(context: Context): Map<String, String> = buildMap {
        fun off(reason: String, vararg tools: String) = tools.forEach { putIfAbsent(it, reason) }
        if (!control()) {
            // Without it the PC cannot tell whether a blocked app is open, so nothing may run.
            off(
                "turn on phone control in the PhonePilot app, under Set up.",
                "device_info", "get_ui_tree", "screenshot", "get_notifications", "get_clipboard", "pull_file", "tap",
                "swipe", "type_text", "press_key", "open_app", "set_clipboard", "push_file", "send_sms", "make_call",
                "delete_file",
            )
        }
        if (!readNotifications()) {
            off("turn on notification reading in the PhonePilot app, under Set up.", "get_notifications")
        }
        if (!files()) {
            off("allow file access in the PhonePilot app, under Set up.", "pull_file", "push_file", "delete_file")
        }
        if (!hasTelephony(context)) off("this device has no phone service.", "send_sms", "make_call")
        if (!has(context, Manifest.permission.SEND_SMS)) {
            off("allow text messages in the PhonePilot app, under Set up.", "send_sms")
        }
        if (!has(context, Manifest.permission.CALL_PHONE)) {
            off("allow calls in the PhonePilot app, under Set up.", "make_call")
        }
        off("Android makes the owner confirm installs on the phone.", "install_app")
    }

    fun phoneName(context: Context): String =
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf(String::isNotBlank)
            ?.take(200) ?: Build.MODEL

    fun appVersion(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"

    private fun app(context: Context): Uri = "package:${context.packageName}".toUri()
    fun appInfo(context: Context) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app(context))
    fun accessibilitySettings() = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
    fun bluetoothSettings() = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
    fun listenerSettings() = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
    fun fileSettings(context: Context) = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, app(context))
    fun notificationSettings(context: Context) = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

    @SuppressLint("BatteryLife") // Google Play restricts this, but the app is sideloaded and stays connected.
    fun batterySettings(context: Context) =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app(context))
}
