package app.phonepilot.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.phonepilot.PhonePilot
import app.phonepilot.net.Bluetooth
import app.phonepilot.service.ConnectionService
import app.phonepilot.tools.Access

private data class Step(
    val title: String,
    val why: String,
    val done: Boolean,
    val needed: Boolean = false,
    /** Set when Android shows a simple question. Otherwise a settings page opens. */
    val permission: String? = null,
    val settings: (Context) -> Intent = Access::appInfo,
    val restricted: Boolean = false,
)

private fun steps(context: Context): List<Step> = buildList {
    add(
        Step(
            "Show notifications",
            "PhonePilot only runs while you can see its notification, which has a STOP button.",
            Access.notificationsAllowed(context),
            needed = true,
            permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null,
            settings = Access::notificationSettings,
        ),
    )
    add(
        Step(
            "Phone control",
            "Lets the PC read the screen, tap, type and take screenshots. Every tool needs it, because it also " +
                "shows whether a blocked app is open. In the list, open PhonePilot and turn it on.",
            Access.control(),
            needed = true,
            settings = { Access.accessibilitySettings() },
            restricted = true,
        ),
    )
    if (Build.VERSION.SDK_INT >= 37) {
        add(
            Step(
                "Local network",
                "Needed to reach your PC over Wi-Fi. USB works without it.",
                Access.localNetwork(context),
                permission = Access.LOCAL_NETWORK,
            ),
        )
    }
    val address = PhonePilot.pc.value?.bluetooth
    add(
        Step(
            "Bluetooth",
            "Lets PhonePilot reach your PC without USB or Wi-Fi. It is slower: screenshots are smaller and only " +
                "small files can be copied. " + if (address == null) {
                "Connect to the PC by USB or Wi-Fi once, so the phone learns where to find it."
            } else {
                "The PC must also be paired in Android's Bluetooth settings."
            },
            address != null && Bluetooth.device(context, address) != null,
            permission = if (Access.bluetooth(context)) null else Manifest.permission.BLUETOOTH_CONNECT,
            settings = { if (Access.bluetooth(it)) Access.bluetoothSettings() else Access.appInfo(it) },
        ),
    )
    add(
        Step(
            "Stay connected",
            "Android pauses apps while the phone sleeps. This lets PhonePilot keep its connection. It uses some " +
                "battery. Some phones have extra battery settings that can still close it.",
            Access.ignoresBattery(context),
            settings = Access::batterySettings,
        ),
    )
    add(
        Step(
            "Read notifications",
            "Lets the PC list your current notifications. Android hides some private ones, such as login codes.",
            Access.readNotifications(),
            settings = { Access.listenerSettings() },
            restricted = true,
        ),
    )
    add(
        Step(
            "Files",
            "Lets the PC copy files to and from shared storage, such as Downloads and Pictures.",
            Access.files(),
            settings = Access::fileSettings,
        ),
    )
    if (Access.hasTelephony(context)) {
        add(
            Step(
                "Text messages",
                "Lets the PC send a text message, after you approve each one on the PC.",
                Access.has(context, Manifest.permission.SEND_SMS),
                permission = Manifest.permission.SEND_SMS,
                restricted = true,
            ),
        )
        add(
            Step(
                "Phone calls",
                "Lets the PC start a call, after you approve each one on the PC.",
                Access.has(context, Manifest.permission.CALL_PHONE),
                permission = Manifest.permission.CALL_PHONE,
            ),
        )
    }
}

@Composable
fun SetupSummary(onSetup: () -> Unit) {
    // Reading this state redraws the list whenever a permission changes.
    PhonePilot.unavailable.collectAsStateWithLifecycle().value
    val missing = steps(LocalContext.current).filter { it.needed && !it.done }
    if (missing.isEmpty()) {
        OutlinedButton(onSetup, Modifier.fillMaxWidth()) { Text("Set up") }
    } else {
        Text("Still needed: ${missing.joinToString { it.title.lowercase() }}.")
        Button(onSetup, Modifier.fillMaxWidth()) { Text("Set up") }
    }
}

@Composable
fun SetupPage(onDone: () -> Unit) {
    val context = LocalContext.current
    val access by PhonePilot.unavailable.collectAsStateWithLifecycle()
    val pc by PhonePilot.pc.collectAsStateWithLifecycle()
    // Counts returns from settings pages and questions, so the steps are checked again each time.
    var visits by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        visits++
        onPauseOrDispose { }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        PhonePilot.refreshAccess()
        ConnectionService.start(context)
    }
    fun open(intent: Intent) = try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        context.startActivity(Access.appInfo(context))
    }

    PageColumn("Set up") {
        Text("Turn on only what you want to use. You can turn anything off again in Android settings.")
        for (step in remember(access, pc, visits) { steps(context) }) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
                    Text(step.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    Text(step.why)
                    if (step.done) {
                        Text("On", color = MaterialTheme.colorScheme.primary)
                    } else {
                        if (step.restricted && Build.VERSION.SDK_INT >= 33) RestrictedHelp { open(Access.appInfo(context)) }
                        if (step.permission != null) Button({ ask.launch(step.permission) }) { Text("Allow") }
                        if (step.permission == null) Button({ open(step.settings(context)) }) { Text("Open settings") }
                        if (step.permission != null) {
                            TextButton({ open(step.settings(context)) }) { Text("Nothing happens? Open settings") }
                        }
                    }
                }
            }
        }
        UpdateSettings()
        Button(onDone, Modifier.fillMaxWidth()) { Text("Done") }
        Credit()
    }
}

/** Android greys these settings out for apps that were not installed from a store. */
@Composable
private fun RestrictedHelp(onOpen: () -> Unit) {
    Text(
        "If Android says \"Restricted setting\": try to turn it on once, then open App info, tap the three dots at " +
            "the top right, choose \"Allow restricted settings\", and try again.",
        style = MaterialTheme.typography.bodySmall,
    )
    TextButton(onOpen) { Text("Open App info") }
}
