package app.phonepilot.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.phonepilot.update.Activity
import app.phonepilot.update.Updates
import java.text.DateFormat
import java.util.Date

/** On the home screen, only when there is a newer version. */
@Composable
fun UpdateCard() {
    val state by Updates.state.collectAsStateWithLifecycle()
    val release = state.available ?: return
    val context = LocalContext.current
    // Runs only while the app is on the screen, because Android does not let it ask from the background.
    LaunchedEffect(state.question) {
        state.question?.let {
            Updates.questionShown()
            context.startActivity(it)
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
            Text(
                "PhonePilot ${release.version} is available",
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
            when (state.activity) {
                Activity.DOWNLOADING -> {
                    Text("Downloading... ${state.percent}%")
                    LinearProgressIndicator({ state.percent / 100f }, Modifier.fillMaxWidth())
                }
                Activity.INSTALLING -> Text("Android asks you to confirm, then closes PhonePilot to update it.")
                else -> Text(
                    "You have ${state.version}. The download is ${release.size / 1_000_000} MB. Your pairing and " +
                        "permissions stay. Update PhonePilot on the PC too.",
                )
            }
            state.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (state.activity == Activity.IDLE) {
                Button(Updates::install, Modifier.fillMaxWidth()) { Text("Update") }
                TextButton({ context.startActivity(Intent(Intent.ACTION_VIEW, release.page.toUri())) }) {
                    Text("What is new")
                }
            }
        }
    }
}

/** On the Set up page. */
@Composable
fun UpdateSettings() {
    val state by Updates.state.collectAsStateWithLifecycle()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
            Text("Updates", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            Row(
                Modifier.fillMaxWidth().toggleable(state.automatic, role = Role.Switch, onValueChange = Updates::setAutomatic),
                Arrangement.SpaceBetween,
                Alignment.CenterVertically,
            ) {
                Text("Look for new versions once a day", Modifier.weight(1f))
                Switch(state.automatic, null)
            }
            Text(
                "PhonePilot asks GitHub for its latest version. GitHub sees your internet address, as with any " +
                    "website, but nothing about you or your PC. Nothing is installed until you tap Update.",
            )
            val checked = state.checkedAt
            Text(
                when {
                    state.available != null -> "Version ${state.available?.version} is available. Update on the home screen."
                    checked != null -> "${state.version} is the latest version. Last checked " +
                        "${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(checked))}."
                    else -> "You have version ${state.version}."
                },
            )
            state.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            OutlinedButton(Updates::check, enabled = state.activity == Activity.IDLE) {
                Text(if (state.activity == Activity.CHECKING) "Checking..." else "Check now")
            }
        }
    }
}
