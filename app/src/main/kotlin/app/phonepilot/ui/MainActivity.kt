package app.phonepilot.ui

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.phonepilot.PhonePilot
import app.phonepilot.service.ConnectionService
import app.phonepilot.update.Updates
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { PhonePilotTheme { App() } }
    }

    override fun onResume() {
        super.onResume()
        // The owner may be coming back from a settings page.
        PhonePilot.refreshAccess()
        ConnectionService.start(this)
        Updates.checkIfDue()
    }
}

private enum class Page { HOME, SETUP, PAIR }

@Composable
private fun PhonePilotTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors) { Surface(Modifier.fillMaxSize(), content = content) }
}

@Composable
private fun App() {
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    BackHandler(enabled = page != Page.HOME) { page = Page.HOME }
    when (page) {
        Page.HOME -> HomePage(onSetup = { page = Page.SETUP }, onPair = { page = Page.PAIR })
        Page.SETUP -> SetupPage(onDone = { page = Page.HOME })
        Page.PAIR -> PairPage(onDone = { page = Page.HOME })
    }
}

/** A scrolling page with a title, used by every screen. */
@Composable
fun PageColumn(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
        content()
    }
}

@Composable
private fun HomePage(onSetup: () -> Unit, onPair: () -> Unit) {
    val pc by PhonePilot.pc.collectAsStateWithLifecycle()
    val stopped by PhonePilot.stopped.collectAsStateWithLifecycle()
    val problem by PhonePilot.problem.collectAsStateWithLifecycle()
    var confirmUnpair by remember { mutableStateOf(false) }

    PageColumn("PhonePilot") {
        StatusCard()
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (pc != null) StopButton(stopped)
        UpdateCard()
        SetupSummary(onSetup)
        if (pc == null) {
            Button(onPair, Modifier.fillMaxWidth()) { Text("Pair with a PC") }
        } else {
            RecentActions()
            OutlinedButton({ confirmUnpair = true }, Modifier.fillMaxWidth()) { Text("Unpair") }
        }
    }
    if (confirmUnpair) {
        AlertDialog(
            onDismissRequest = { confirmUnpair = false },
            title = { Text("Unpair from ${pc?.name}?") },
            text = { Text("The PC can no longer reach this phone through the app. You can pair again at any time.") },
            confirmButton = {
                TextButton({
                    confirmUnpair = false
                    PhonePilot.unpair()
                }) { Text("Unpair") }
            },
            dismissButton = { TextButton({ confirmUnpair = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun StatusCard() {
    val pc by PhonePilot.pc.collectAsStateWithLifecycle()
    val links by PhonePilot.links.collectAsStateWithLifecycle()
    val (title, detail) = when {
        pc == null -> "Not paired" to "Press Pair a phone in PhonePilot on your PC, then tap Pair with a PC here."
        links.isEmpty() -> "Looking for ${pc?.name}" to "Start PhonePilot on the PC. Use a USB cable, the same Wi-Fi or Bluetooth."
        else -> "Connected to ${pc?.name}" to "Over ${links.sorted().joinToString(" and ") { it.label }}"
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(detail)
        }
    }
}

@Composable
private fun StopButton(stopped: Boolean) {
    // This button appears where STOP was, so a second hurried tap must not undo STOP.
    var confirm by remember(stopped) { mutableStateOf(false) }
    if (stopped) {
        Text("Stopped. The PC cannot do anything on this phone.", fontWeight = FontWeight.Bold)
        Button({ confirm = true }, Modifier.fillMaxWidth()) { Text("Allow the PC to act again") }
        if (confirm) {
            AlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text("Allow the PC to act again?") },
                confirmButton = { TextButton({ PhonePilot.setStopped(false) }) { Text("Allow") } },
                dismissButton = { TextButton({ confirm = false }) { Text("Stay stopped") } },
            )
        }
        return
    }
    Button(
        { PhonePilot.setStopped(true) },
        Modifier.fillMaxWidth().heightIn(min = 88.dp),
        colors = ButtonDefaults.buttonColors(MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError),
    ) { Text("STOP", style = MaterialTheme.typography.headlineLarge) }
}

@Composable
private fun RecentActions() {
    val recent by PhonePilot.recent.collectAsStateWithLifecycle()
    Text("Recent actions", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    if (recent.isEmpty()) Text("Nothing yet.")
    val format = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }
    for (action in recent.take(20)) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
            Text(action.tool.replace('_', ' '))
            Text("${if (action.outcome == "ok") "done" else action.outcome.replace('_', ' ')}, ${format.format(Date(action.time))}")
        }
    }
}
