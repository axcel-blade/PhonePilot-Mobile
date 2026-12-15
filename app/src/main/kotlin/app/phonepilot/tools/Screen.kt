package app.phonepilot.tools

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import app.phonepilot.protocol.PhoneException
import app.phonepilot.service.ControlService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.random.Random
import androidx.core.graphics.scale
import kotlin.math.roundToInt

/** Everything that looks at or touches the screen, through the accessibility service. */
class Screen {
    private class Element(val node: AccessibilityNodeInfo, val key: List<Any>)

    private val service: ControlService
        get() = ControlService.instance ?: throw PhoneException(
            "unsupported",
            "Phone control is turned off.",
            "Turn it on in the PhonePilot app, under Set up.",
        )

    // The random start means IDs from before a restart are never mistaken for new ones.
    private var snapshot = Random.nextInt(1, 1_000_000)
    private var elements = emptyList<Element>()

    suspend fun foreground(): JsonObject {
        val system = service
        val locked = system.getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            !system.getSystemService(PowerManager::class.java).isInteractive
        // Windows are briefly unreadable while Android switches screens, so look again before giving up.
        repeat(6) { attempt ->
            if (attempt > 0) delay(250)
            val apps = visibleApps() ?: return@repeat
            val shade = system.rootInActiveWindow?.packageName == SYSTEM_UI
            if (apps.isEmpty() && !locked && !shade) return@repeat
            val size = size()
            return buildJsonObject {
                putJsonArray("apps") { apps.forEach { add(it) } }
                put("systemSurface", locked || shade)
                putJsonObject("screen") {
                    put("width", size.x)
                    put("height", size.y)
                }
            }
        }
        if (locked) {
            return buildJsonObject {
                putJsonArray("apps") {}
                put("systemSurface", true)
            }
        }
        throw PhoneException(
            "foreground_unknown",
            "The phone could not tell which app is on screen, so it did nothing.",
            "Wait a moment and try again.",
        )
    }

    /** Every app with a visible window, including split screen, floating windows and overlays. */
    private fun visibleApps(): Set<String>? {
        val apps = mutableSetOf<String>()
        for (window in service.windows) {
            val app = window.root?.packageName?.toString()
            when (window.type) {
                // An app window that cannot be read could belong to a blocked app.
                AccessibilityWindowInfo.TYPE_APPLICATION -> apps += app ?: return null
                AccessibilityWindowInfo.TYPE_SYSTEM -> if (app != null && app != SYSTEM_UI) apps += app
                else -> Unit
            }
        }
        return apps
    }

    private fun size(): Point {
        val bounds = service.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        return Point(bounds.width(), bounds.height())
    }

    fun uiTree(): JsonObject {
        val active = service.rootInActiveWindow ?: throw PhoneException(
            "action_failed",
            "Android did not return the screen contents.",
            "Wait a moment and try again, or use screenshot.",
        )
        val activeBounds = Rect().also(active::getBoundsInScreen)
        // In split screen, also list the other half. Windows behind the active one are left out.
        val others = service.windows.filter { window ->
            val bounds = Rect().also(window::getBoundsInScreen)
            window.type == AccessibilityWindowInfo.TYPE_APPLICATION && window.id != active.windowId &&
                !Rect.intersects(bounds, activeBounds)
        }
        val found = mutableListOf<Element>()
        var truncated = false
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (!node.isVisibleToUser || depth > MAX_DEPTH) return
            if (found.size >= MAX_ELEMENTS) {
                truncated = true
                return
            }
            if (isUseful(node)) found += Element(node, keyOf(node))
            for (index in 0 until node.childCount) node.getChild(index)?.let { visit(it, depth + 1) }
        }
        visit(active, 0)
        others.forEach { window -> window.root?.let { visit(it, 0) } }
        snapshot++
        elements = found
        return buildJsonObject {
            put("app", active.packageName?.toString().orEmpty())
            put("truncated", truncated)
            putJsonArray("elements") {
                found.forEachIndexed { index, element -> addJsonObject { describe(element.node, index) } }
            }
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.describe(node: AccessibilityNodeInfo, index: Int) {
        val bounds = boundsOf(node)
        put("id", "a$snapshot:$index")
        put("role", roleOf(node))
        if (!isPassword(node)) {
            labelOf(node)?.let { put("text", it.take(MAX_TEXT)) }
            node.contentDescription?.toString()?.takeIf(String::isNotBlank)?.let { put("description", it.take(MAX_TEXT)) }
        }
        node.viewIdResourceName?.substringAfterLast('/')?.let { put("resource", it) }
        putJsonArray("bounds") { listOf(bounds.left, bounds.top, bounds.right, bounds.bottom).forEach { add(it) } }
        val flags = buildList {
            if (node.isClickable) add("clickable")
            if (node.isEditable) add("editable")
            if (node.isScrollable) add("scrollable")
            if (isChecked(node)) add("checked")
            if (node.isSelected) add("selected")
            if (node.isFocused) add("focused")
            if (!node.isEnabled) add("disabled")
            if (isPassword(node)) add("password")
        }
        if (flags.isNotEmpty()) putJsonArray("flags") { flags.forEach { add(it) } }
    }

    suspend fun tap(elementId: String?, x: Int?, y: Int?) {
        val point = if (elementId != null) find(elementId) else Point(x!!, y!!)
        refusePasswordKeyboard(point)
        val path = Path().apply { moveTo(point.x.toFloat(), point.y.toFloat()) }
        gesture(GestureDescription.StrokeDescription(path, 0, 60))
    }

    suspend fun swipe(from: Point, to: Point, durationMs: Long) {
        refusePasswordKeyboard(from, to)
        val path = Path().apply {
            moveTo(from.x.toFloat(), from.y.toFloat())
            lineTo(to.x.toFloat(), to.y.toFloat())
        }
        gesture(GestureDescription.StrokeDescription(path, 0, durationMs))
    }

    /** Looks at the element again, so a tap never lands on something that moved, changed or is covered. */
    private fun find(id: String): Point {
        val match = Regex("a(\\d+):(\\d+)").matchEntire(id)
        val element = match?.takeIf { it.groupValues[1] == snapshot.toString() }
            ?.let { elements.getOrNull(it.groupValues[2].toIntOrNull() ?: -1) }
        val node = element?.node
        if (node == null || !node.refresh() || !node.isVisibleToUser || keyOf(node) != element.key) {
            throw PhoneException(
                "stale_element",
                "That element is no longer on screen in the same place.",
                "Call get_ui_tree again and use a new ID.",
            )
        }
        val bounds = boundsOf(node)
        val center = Point(bounds.centerX(), bounds.centerY())
        val top = service.windows
            .filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            .filter { window -> Rect().also(window::getBoundsInScreen).contains(center.x, center.y) }
            .maxByOrNull { it.layer }
        if (top != null && top.id != node.windowId) {
            throw PhoneException(
                "stale_element",
                "That element is covered by something else, such as the keyboard or a popup.",
                "Close what covers it or scroll, then call get_ui_tree again.",
            )
        }
        return center
    }

    private suspend fun gesture(stroke: GestureDescription.StrokeDescription) {
        val description = GestureDescription.Builder().addStroke(stroke).build()
        val done = suspendCancellableCoroutine { next ->
            val callback = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) = next.resume(true)
                override fun onCancelled(gestureDescription: GestureDescription?) = next.resume(false)
            }
            if (!service.dispatchGesture(description, callback, null)) next.resume(false)
        }
        if (!done) {
            throw PhoneException(
                "action_failed",
                "Android cancelled the gesture. This happens when someone touches the screen.",
                "Check the screen, then try again.",
            )
        }
    }

    private fun focusedInput(): AccessibilityNodeInfo? = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    /** Tapping keys on the on-screen keyboard would be a way to type into a password field. */
    private fun refusePasswordKeyboard(vararg points: Point) {
        val keyboard = service.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return
        val bounds = Rect().also(keyboard::getBoundsInScreen)
        if (points.none { bounds.contains(it.x, it.y) }) return
        if (focusedInput()?.let(::looksLikePassword) == true) {
            throw PhoneException(
                "password_field",
                "The keyboard is open for a password field.",
                "Let the owner type the password on the phone, or use press_key back to close the keyboard.",
            )
        }
    }

    private fun editableInput(): AccessibilityNodeInfo {
        val node = focusedInput()
        if (node != null && looksLikePassword(node)) {
            throw PhoneException(
                "password_field",
                "A password field has focus. PhonePilot never types passwords.",
                "Let the owner type it on the phone.",
            )
        }
        if (node == null || !node.isEditable) {
            throw PhoneException("action_failed", "No text field has focus.", "Tap a text field first.")
        }
        return node
    }

    fun typeText(text: String) = edit(editableInput()) { before, start, end ->
        before.replaceRange(start, end, text) to start + text.length
    }

    fun deleteCharacter() = edit(editableInput()) { before, start, end ->
        if (start != end) {
            before.removeRange(start, end) to start
        } else if (start > 0) {
            val from = before.offsetByCodePoints(start, -1)
            before.removeRange(from, start) to from
        } else {
            before to 0
        }
    }

    private fun edit(node: AccessibilityNodeInfo, change: (String, Int, Int) -> Pair<String, Int>) {
        val before = labelOf(node).orEmpty()
        val selection = listOf(node.textSelectionStart, node.textSelectionEnd)
            .map { if (it in 0..before.length) it else before.length }.sorted()
        val (after, cursor) = change(before, selection[0], selection[1])
        if (after == before) return
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, after)
        }
        val accepted = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        if (!accepted || !node.refresh() || labelOf(node).orEmpty() == before) {
            throw PhoneException(
                "action_failed",
                "This text field did not accept the text.",
                "Some apps and games do not allow it. Tap the on-screen keyboard instead.",
            )
        }
        val place = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, place)
    }

    fun pressEnter() {
        val node = focusedInput()
        if (node?.performAction(AccessibilityAction.ACTION_IME_ENTER.id) != true) {
            throw PhoneException("action_failed", "Enter only works in a text field.", "Tap a text field first.")
        }
    }

    fun global(action: Int) {
        if (!service.performGlobalAction(action)) throw PhoneException("action_failed", "Android refused that key.")
    }

    suspend fun screenshot(small: Boolean): JsonObject {
        repeat(4) { attempt ->
            // Android allows only a few screenshots per second.
            if (attempt > 0) delay(400)
            when (val shot = takeScreenshot()) {
                is Bitmap -> return encode(shot, small)
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> Unit
                else -> throw PhoneException("action_failed", "Android did not return a screenshot.")
            }
        }
        throw PhoneException("action_failed", "Screenshots were requested too quickly.", "Wait a second and try again.")
    }

    /** Returns a bitmap, or Android's error number. */
    private suspend fun takeScreenshot(): Any = suspendCancellableCoroutine { next ->
        val callback = object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                val bitmap = screenshot.hardwareBuffer.use { buffer ->
                    Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                }
                next.resume(bitmap ?: 0)
            }
            override fun onFailure(errorCode: Int) = next.resume(errorCode)
        }
        service.takeScreenshot(Display.DEFAULT_DISPLAY, Dispatchers.Default.asExecutor(), callback)
    }

    private fun encode(screen: Bitmap, small: Boolean): JsonObject {
        val factor = if (small) shrinkFactor(screen.width, screen.height) else 1f
        val bitmap = if (factor == 1f) {
            screen
        } else {
            screen.scale((screen.width * factor).roundToInt(), (screen.height * factor).roundToInt())
        }
        val bytes = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, if (small) 60 else 85, bytes)
        return buildJsonObject {
            put("mimeType", "image/jpeg")
            put("width", bitmap.width)
            put("height", bitmap.height)
            if (bitmap !== screen) {
                // The PC needs these to turn a place in the picture into a place on the screen.
                put("screenWidth", screen.width)
                put("screenHeight", screen.height)
            }
            put("data", Base64.getEncoder().encodeToString(bytes.toByteArray()))
        }
    }

    private fun boundsOf(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)

    private fun keyOf(node: AccessibilityNodeInfo): List<Any> = listOf(
        roleOf(node),
        labelOf(node).orEmpty(),
        node.contentDescription?.toString().orEmpty(),
        node.viewIdResourceName.orEmpty(),
        boundsOf(node).flattenToString(),
    )

    private fun isUseful(node: AccessibilityNodeInfo): Boolean {
        if (boundsOf(node).isEmpty) return false
        return !labelOf(node).isNullOrBlank() || !node.contentDescription.isNullOrBlank() || node.isClickable ||
            node.isEditable || node.isScrollable
    }

    private fun labelOf(node: AccessibilityNodeInfo): String? =
        node.text?.toString()?.takeIf { it.isNotEmpty() && !node.isShowingHintText }

    @Suppress("DEPRECATION") // getChecked() only exists since Android 16
    private fun isChecked(node: AccessibilityNodeInfo) =
        if (Build.VERSION.SDK_INT >= 36) node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE else node.isChecked

    private fun roleOf(node: AccessibilityNodeInfo): String {
        val name = node.className?.toString()?.substringAfterLast('.').orEmpty()
        if (node.isEditable) return "textbox"
        return ROLES.firstOrNull { (part, _) -> part in name }?.second ?: "group"
    }

    companion object {
        private const val SMALL_SIDE = 1200

        /** How much to shrink a picture so its longest side fits. Never enlarges it. */
        fun shrinkFactor(width: Int, height: Int): Float = minOf(1f, SMALL_SIDE.toFloat() / maxOf(width, height))

        private const val SYSTEM_UI = "com.android.systemui"
        private const val MAX_ELEMENTS = 400
        private const val MAX_TEXT = 500
        private const val MAX_DEPTH = 100

        private val ROLES = listOf(
            "EditText" to "textbox", "Switch" to "switch", "ToggleButton" to "switch", "CheckBox" to "checkbox",
            "RadioButton" to "radio", "Button" to "button", "Image" to "image", "TextView" to "text",
            "RecyclerView" to "list", "ListView" to "list", "GridView" to "list", "ScrollView" to "scroll",
            "ViewPager" to "scroll", "WebView" to "web", "SeekBar" to "slider", "ProgressBar" to "progress",
        )

        private fun isPassword(node: AccessibilityNodeInfo) =
            node.isPassword || PasswordRules.isPasswordType(node.inputType)

        private fun looksLikePassword(node: AccessibilityNodeInfo) = isPassword(node) ||
            PasswordRules.soundsLikePassword(
                "${node.viewIdResourceName?.substringAfterLast('/')} ${node.contentDescription} ${node.hintText}",
            )
    }
}

/** Finds password fields that are not marked as such, for example after "show password" is used. */
object PasswordRules {
    private val NAMES = Regex("passw|passcode|passphrase|(^|[^a-z])(pin|otp|cvv|cvc)([^a-z]|$)", RegexOption.IGNORE_CASE)

    fun isPasswordType(inputType: Int): Boolean {
        val variation = inputType and 0xff0
        return when (inputType and 0xf) {
            1 -> variation == 0x80 || variation == 0x90 || variation == 0xe0
            2 -> variation == 0x10
            else -> false
        }
    }

    fun soundsLikePassword(text: String) = NAMES.containsMatchIn(text)
}
