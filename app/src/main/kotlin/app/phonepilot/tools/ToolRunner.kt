package app.phonepilot.tools

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.view.WindowManager
import app.phonepilot.PhonePilot
import app.phonepilot.protocol.PhoneException
import app.phonepilot.protocol.Protocol
import app.phonepilot.protocol.int
import app.phonepilot.protocol.long
import app.phonepilot.protocol.string
import app.phonepilot.service.ControlService
import app.phonepilot.service.NotificationAccess
import app.phonepilot.service.stoppedError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Runs one request from the PC. The PC decides what is permitted; STOP on the phone always wins. */
class ToolRunner(private val context: Context) {
    private val screen = Screen()
    private val files = SharedFiles(Environment.getExternalStorageDirectory())
    private val telephone = Telephone(context)
    private val turn = Mutex()

    /** Over a slow link, screenshots are made smaller. */
    suspend fun run(method: String, params: JsonObject, slow: Boolean): JsonObject = turn.withLock {
        val isTool = method in Protocol.toolNames
        try {
            checkAllowed(method)
            val result = execute(method, params, slow)
            if (isTool) PhonePilot.record(method, "ok")
            result
        } catch (error: CancellationException) {
            if (isTool) PhonePilot.record(method, "cancelled")
            throw error
        } catch (error: PhoneException) {
            if (isTool) PhonePilot.record(method, error.code)
            throw error
        }
    }

    fun close() = files.clearUploads()

    private fun checkAllowed(method: String) {
        if (PhonePilot.stopped.value) {
            files.clearUploads()
            throw stoppedError()
        }
        val tool = when (method) {
            "file_stat", "file_read" -> "pull_file"
            "file_write" -> "push_file"
            else -> method
        }
        // Looked up again each time, because the owner can change it at any moment.
        Access.unavailableTools(context)[tool]?.let {
            throw PhoneException("unsupported", "Not available on this phone: $it")
        }
    }

    private suspend fun execute(method: String, params: JsonObject, slow: Boolean): JsonObject {
        fun text(name: String) = params.string(name).orEmpty()
        fun point(x: String, y: String) = Point(params.int(x) ?: 0, params.int(y) ?: 0)
        when (method) {
            "get_foreground" -> return screen.foreground()
            "device_info" -> return deviceInfo()
            "get_ui_tree" -> return screen.uiTree()
            "screenshot" -> return screen.screenshot(small = slow)
            "get_notifications" -> return notifications()
            "get_clipboard" -> ClipboardActivity.read().let { return buildJsonObject { put("text", it) } }
            "file_stat" -> return buildJsonObject { put("size", files.size(text("remotePath"))) }
            "file_read" -> return buildJsonObject {
                put("data", files.read(text("remotePath"), params.long("offset") ?: 0, params.int("length") ?: 0))
            }
            "file_write" -> {
                val last = (params["last"] as JsonPrimitive).boolean
                files.write(text("remotePath"), text("uploadId"), params.long("offset") ?: 0, text("data"), last)
                return JsonObject(emptyMap())
            }
            "tap" -> screen.tap(params.string("elementId"), params.int("x"), params.int("y"))
            "swipe" -> screen.swipe(point("x1", "y1"), point("x2", "y2"), params.long("durationMs") ?: 300)
            "type_text" -> screen.typeText(text("text"))
            "press_key" -> pressKey(text("key"))
            "open_app" -> return openApp(text("package"))
            "set_clipboard" -> context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("PhonePilot", text("text")))
            "send_sms" -> telephone.sendSms(text("to"), text("body"))
            "make_call" -> telephone.call(text("to"))
            "delete_file" -> files.delete(text("remotePath"))
            else -> throw PhoneException("unsupported", "The app does not support $method.")
        }
        return buildJsonObject { put("sent", true) }
    }

    private fun deviceInfo(): JsonObject {
        val screen = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val battery = context.getSystemService(BatteryManager::class.java)
        return buildJsonObject {
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("androidVersion", Build.VERSION.RELEASE)
            put("sdk", Build.VERSION.SDK_INT)
            putJsonObject("screen") {
                put("width", screen.width())
                put("height", screen.height())
            }
            put("batteryPercent", battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
        }
    }

    private fun notifications(): JsonObject {
        val listener = NotificationAccess.instance
            ?: throw PhoneException("unsupported", "Notification reading is turned off.")
        return buildJsonObject {
            putJsonArray("notifications") {
                for (item in listener.activeNotifications.orEmpty()) {
                    val extras = item.notification.extras
                    fun extra(name: String) = extras.getCharSequence(name)?.toString()?.take(1000)
                    addJsonObject {
                        put("app", item.packageName)
                        extra(Notification.EXTRA_TITLE)?.let { put("title", it) }
                        (extra(Notification.EXTRA_BIG_TEXT) ?: extra(Notification.EXTRA_TEXT))?.let { put("text", it) }
                    }
                }
            }
        }
    }

    private suspend fun pressKey(key: String) {
        when (key) {
            "home" -> screen.global(AccessibilityService.GLOBAL_ACTION_HOME)
            "back" -> screen.global(AccessibilityService.GLOBAL_ACTION_BACK)
            "recents" -> screen.global(AccessibilityService.GLOBAL_ACTION_RECENTS)
            "enter" -> screen.pressEnter()
            "delete" -> screen.deleteCharacter()
            "up", "down", "left", "right" -> arrow(key)
            "volume_up", "volume_down" -> {
                val direction = if (key == "volume_up") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                context.getSystemService(AudioManager::class.java)
                    .adjustSuggestedStreamVolume(direction, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI)
            }
            "wake" -> wake()
            else -> throw PhoneException("unsupported", "Android does not let apps press $key.")
        }
    }

    private fun arrow(key: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            throw PhoneException("unsupported", "Arrow keys need Android 13 or newer.")
        }
        screen.global(
            when (key) {
                "up" -> AccessibilityService.GLOBAL_ACTION_DPAD_UP
                "down" -> AccessibilityService.GLOBAL_ACTION_DPAD_DOWN
                "left" -> AccessibilityService.GLOBAL_ACTION_DPAD_LEFT
                else -> AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT
            },
        )
    }

    /** Turns the screen on. It does not unlock the phone. */
    private suspend fun wake() {
        val power = context.getSystemService(PowerManager::class.java)
        if (power.isInteractive) return
        @Suppress("DEPRECATION") // the replacement only works from a visible screen of the app itself
        val level = PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP
        power.newWakeLock(level, "PhonePilot:wake").acquire(3000)
        repeat(10) {
            if (power.isInteractive) return
            delay(100)
        }
        throw PhoneException("unsupported", "Android did not let PhonePilot turn the screen on.", "Press the power button.")
    }

    private suspend fun openApp(app: String): JsonObject {
        val intent = context.packageManager.getLaunchIntentForPackage(app) ?: throw PhoneException(
            "not_found",
            "$app is not installed or cannot be opened.",
            "Check the package name.",
        )
        (ControlService.instance ?: context).startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        repeat(10) {
            delay(300)
            if (ControlService.instance?.rootInActiveWindow?.packageName == app) {
                return buildJsonObject { put("opened", true) }
            }
        }
        return buildJsonObject {
            put("opened", false)
            put("note", "Android accepted the request, but the app is not in front. Check the screen.")
        }
    }
}
