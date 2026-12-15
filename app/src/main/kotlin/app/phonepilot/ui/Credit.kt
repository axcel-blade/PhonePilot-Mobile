package app.phonepilot.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import app.phonepilot.R

/** Who made the app. The logo has a version for light and dark mode, and must be at least 120 dp high. */
@Composable
fun Credit() {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 24.dp),
        Arrangement.spacedBy(12.dp),
        Alignment.CenterHorizontally,
    ) {
        Image(
            painterResource(R.drawable.axcel_developed_by_stacked),
            contentDescription = "Developed by Axcel Blade",
        )
        Text("© 2026 Axcel Blade. MIT License.", style = MaterialTheme.typography.bodySmall)
    }
}
