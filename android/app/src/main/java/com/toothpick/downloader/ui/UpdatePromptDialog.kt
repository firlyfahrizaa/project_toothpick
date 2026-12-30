package com.toothpick.downloader.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.toothpick.downloader.formatBytes
import com.toothpick.downloader.update.AppUpdater
import com.toothpick.downloader.update.ReleaseInfo

@Composable
fun UpdatePromptDialog(
    currentVersion: String,
    release: ReleaseInfo,
    onUpdateNow: () -> Unit,
    onLater: () -> Unit,
    onDontShowToday: () -> Unit,
) {
    val formattedChangelog = remember(release.releaseNotes) {
        AppUpdater.formatChangelogForDialog(release.releaseNotes)
    }
    val curLabel = if (currentVersion.startsWith("v", ignoreCase = true)) currentVersion else "v$currentVersion"
    val nextLabel = if (release.tagName.startsWith("v", ignoreCase = true)) release.tagName else "v${release.tagName}"
    val sizeText = release.apkSizeBytes?.takeIf { it > 0L }?.let { " · ${formatBytes(it)}" }.orEmpty()

    AlertDialog(
        onDismissRequest = onLater,
        icon = {
            Icon(
                imageVector = Icons.Rounded.SystemUpdate,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(30.dp),
            )
        },
        title = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "Update Available",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "$curLabel → $nextLabel$sizeText",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Changelog",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = formattedChangelog,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 64.dp, max = 260.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp),
                    )
                }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        onClick = onUpdateNow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Update Now")
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = onDontShowToday) {
                            Text("Don't show this today")
                        }
                        Spacer(Modifier.width(4.dp))
                        TextButton(onClick = onLater) {
                            Text("Later")
                        }
                    }
                }
            }
        },
        confirmButton = {},
    )
}

@Composable
fun UpdateSignatureMismatchDialog(
    filename: String,
    onTryInstallAnyway: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.SystemUpdate,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(30.dp),
            )
        },
        title = {
            Text(
                text = "One-Time Reinstall Needed",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Your installed Toothpick uses a different signing key from this update, so Android will reject a direct overwrite (\"App not installed\").",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "1. Your new APK is already saved at:\n   Downloads/Toothpick/$filename\n" +
                            "2. Uninstall your old Toothpick app once.\n" +
                            "3. Open File Manager → Downloads/Toothpick and tap the APK to install.\n" +
                            "4. Future updates after this will install directly without uninstalling.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("Got It")
            }
        },
        dismissButton = {
            TextButton(onClick = onTryInstallAnyway) {
                Text("Try Install Anyway")
            }
        },
    )
}
