package app.conduit.android.ui

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.ConduitApp
import app.conduit.android.data.UpdateChannel
import app.conduit.android.data.UpdateController
import app.conduit.android.data.UpdateStatus
import app.conduit.android.data.UpdateUiState
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.SettingsInfoRow
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSegmentedBar
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.ui.theme.SettingsToggleRow
import kotlinx.coroutines.launch
import java.util.Date

/**
 * Settings > App updates: the auto-update and Wi-Fi-only toggles, the release
 * channel, and a manual check with the last-check status. A newer release —
 * downloaded or not — leads with the banner at the top.
 */
@Composable
fun UpdateSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val controller = (context.applicationContext as ConduitApp).updateChecker
    val prefs = controller.prefs
    val state by controller.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var autoEnabled by remember { mutableStateOf(prefs.autoUpdateEnabled) }
    var wifiOnly by remember { mutableStateOf(prefs.wifiOnly) }
    var channel by remember { mutableStateOf(prefs.channel) }

    LaunchedEffect(controller) { controller.refreshDownloaded() }

    val checkedText = remember(state.lastCheckMillis, context) {
        if (state.lastCheckMillis == 0L) {
            tr("Never")
        } else {
            DateFormat.getDateTimeFormat(context).format(Date(state.lastCheckMillis))
        }
    }

    BackHandler(onBack = onBack)
    SettingsSubpageScaffold(
        title = tr("App updates"),
        subtitle = trf("Current version %s", state.currentVersion),
        onBack = onBack,
    ) {
        item(key = "update-banner") {
            UpdateAvailableBanner(controller = controller, state = state)
        }

        item(key = "auto-update") {
            ConduitSectionHeader(title = tr("Auto-update"), horizontalPadding = 0.dp)
            ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    SettingsToggleRow(
                        title = tr("Auto-update"),
                        subtitle = tr("Download new versions automatically, then tap to install."),
                        checked = autoEnabled,
                        onCheckedChange = { value ->
                            autoEnabled = value
                            prefs.autoUpdateEnabled = value
                            if (value) controller.maybeAutoDownloadNow()
                        },
                    )
                    ConduitHairlineDivider()
                    SettingsToggleRow(
                        title = tr("Wi-Fi only"),
                        subtitle = tr("Only download automatically on unmetered networks."),
                        checked = wifiOnly,
                        onCheckedChange = { value ->
                            wifiOnly = value
                            prefs.wifiOnly = value
                        },
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Footnote(tr("With auto-update off, a new version appears here and at the top of Settings instead of downloading."))
        }

        item(key = "channel") {
            ConduitSectionHeader(title = tr("Release channel"), horizontalPadding = 0.dp)
            ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                ) {
                    SettingsSegmentedBar(
                        options = UpdateChannel.entries,
                        selectedOption = channel,
                        labelOf = { it.title },
                        onSelect = { value ->
                            channel = value
                            prefs.channel = value
                            scope.launch { controller.check(force = true) }
                        },
                    )
                    Spacer(Modifier.height(6.dp))
                    Footnote(tr("Pre-release versions may be less stable."))
                }
            }
        }

        item(key = "check") {
            ConduitSectionHeader(title = tr("Version"), horizontalPadding = 0.dp)
            ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                ) {
                    SettingsInfoRow(
                        label = tr("Current version"),
                        value = state.currentVersion.ifBlank { "—" },
                    )
                    SettingsInfoRow(
                        label = tr("Latest version"),
                        value = state.candidate?.version ?: "—",
                    )
                    SettingsInfoRow(
                        label = tr("Last checked"),
                        value = checkedText,
                    )
                    val statusText = updateStatusText(state)
                    if (statusText.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = statusText,
                            style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                            color = ConduitColors.TextSecondary,
                        )
                    }
                    if (state.downloading) {
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = downloadProgressText(state),
                                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                                color = ConduitColors.TextSecondary,
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ConduitAccentButton(
                            label = tr("Check for updates"),
                            icon = Icons.Rounded.Refresh,
                            enabled = !state.checking && !state.downloading,
                            onClick = { scope.launch { controller.check(force = true) } },
                        )
                        if (state.candidate != null && state.downloadedFileName == null && !state.downloading) {
                            Spacer(Modifier.width(10.dp))
                            ConduitAccentButton(
                                label = tr("Download"),
                                icon = Icons.Rounded.SystemUpdateAlt,
                                onClick = { state.candidate?.let { controller.downloadNow(it) } },
                            )
                        }
                        if (state.candidate != null && state.downloadedFileName != null) {
                            Spacer(Modifier.width(10.dp))
                            ConduitAccentButton(
                                label = tr("Install"),
                                icon = Icons.Rounded.SystemUpdateAlt,
                                onClick = { controller.promptInstallDownloaded() },
                            )
                        }
                    }
                    if (state.checking) {
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = tr("Checking for updates…"),
                                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                                color = ConduitColors.TextSecondary,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Footnote(tr("Updates come from GitHub Releases over HTTPS. Android only installs an update signed with the same key as this app."))
        }
    }
}

/**
 * The banner at the top of Settings (and of this screen) when a newer release
 * is seen: Download while it is not on the phone yet, Install once it is.
 * Nothing is drawn while there is no candidate.
 */
@Composable
internal fun UpdateAvailableBanner(controller: UpdateController, state: UpdateUiState) {
    val candidate = state.candidate ?: return
    val downloaded = state.downloadedFileName != null
    SettingsNoticeBanner(
        message = if (downloaded) {
            trf("Version %s is downloaded and ready to install.", candidate.version)
        } else {
            trf("Version %s is available.", candidate.version)
        },
        isPositive = downloaded,
        trailing = {
            TextButton(
                enabled = !state.downloading,
                onClick = {
                    if (downloaded) {
                        controller.promptInstallDownloaded()
                    } else {
                        controller.downloadNow(candidate)
                    }
                },
            ) {
                Text(text = tr(if (downloaded) "Install" else "Download"))
            }
        },
    )
}

/** The status line under the version rows, in the app language. */
private fun updateStatusText(state: UpdateUiState): String = when (state.status) {
    UpdateStatus.CHECKING -> tr("Checking for updates…")
    UpdateStatus.UP_TO_DATE -> tr("You're up to date.")
    UpdateStatus.UPDATE_AVAILABLE -> state.candidate?.let { trf("Version %s is available.", it.version) }.orEmpty()
    UpdateStatus.DOWNLOADING -> downloadProgressText(state)
    UpdateStatus.DOWNLOADED -> state.candidate?.let {
        trf("Version %s is downloaded and ready to install.", it.version)
    }.orEmpty()
    UpdateStatus.FAILED_DOWNLOAD -> tr("The download didn't finish. Try again.")
    UpdateStatus.FAILED_CHECK -> tr("Couldn't check for updates. Try again.")
    UpdateStatus.IDLE -> ""
}

private fun downloadProgressText(state: UpdateUiState): String {
    val fraction = state.downloadFraction
    return if (fraction >= 0f) {
        trf("Downloading… %s percent done", (fraction * 100f).toInt().toString())
    } else {
        tr("Downloading…")
    }
}
