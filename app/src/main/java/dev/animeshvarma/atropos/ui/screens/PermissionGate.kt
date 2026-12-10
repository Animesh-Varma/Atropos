package dev.animeshvarma.atropos.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.animeshvarma.atropos.permission.PermissionSnapshot

/** First-run explanation shown before the system permission dialog. */
@Composable
fun PermissionOnboardingScreen(
    onContinue: () -> Unit
) {
    PermissionScaffold(
        title = "Before you record",
        subtitle = "Atropos needs two permissions. Here is what each one is for."
    ) {
        PermissionRow(
            icon = Icons.Default.CameraAlt,
            title = "Camera — required",
            body = "Records the rolling buffer. Without camera access Atropos cannot record anything."
        )
        PermissionRow(
            icon = Icons.Default.Mic,
            title = "Microphone — optional",
            body = "Adds sound to your recordings. If you decline, Atropos still records, but the video is silent."
        )
        Spacer(modifier = Modifier.height(8.dp))
        Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
            Text("Continue")
        }
    }
}

/** Denial state: says what is blocked and offers a route to system settings. */
@Composable
fun PermissionDeniedScreen(
    snapshot: PermissionSnapshot,
    canAskAgain: Boolean,
    onTryAgain: () -> Unit,
    onOpenSettings: () -> Unit
) {
    PermissionScaffold(
        title = "Camera access is blocked",
        subtitle = "Atropos cannot record video until camera permission is allowed."
    ) {
        PermissionRow(
            icon = Icons.Default.CameraAlt,
            title = "Camera — not allowed",
            body = "Grant camera access in system settings. Atropos re-checks when you return."
        )
        PermissionRow(
            icon = if (snapshot.audioGranted) Icons.Default.Mic else Icons.Default.MicOff,
            title = if (snapshot.audioGranted) "Microphone — allowed" else "Microphone — not allowed",
            body = if (snapshot.audioGranted) {
                "Recordings will include sound."
            } else {
                "Optional. You can still record, but the video will be silent."
            }
        )
        Spacer(modifier = Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Button(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Settings, contentDescription = null)
                Spacer(modifier = Modifier.padding(start = 8.dp))
                Text("Open system settings")
            }
            if (canAskAgain) {
                OutlinedButton(
                    onClick = onTryAgain,
                    modifier = Modifier.fillMaxWidth(),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                ) {
                    Text("Ask again")
                }
            }
        }
    }
}

@Composable
private fun PermissionScaffold(
    title: String,
    subtitle: String,
    content: @Composable () -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        // Match the settings dialog exactly: same shape, same tonal surface.
        // The inner column scrolls so large font scales cannot clip the actions.
        Surface(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .heightIn(max = maxHeight),
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.bodyMedium)
                content()
            }
        }
    }
}

@Composable
private fun PermissionRow(icon: ImageVector, title: String, body: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, contentDescription = null)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(body, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
