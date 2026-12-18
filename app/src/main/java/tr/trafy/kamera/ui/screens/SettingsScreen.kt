package tr.trafy.kamera.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import tr.trafy.kamera.BuildConfig
import tr.trafy.kamera.R
import tr.trafy.kamera.data.model.DeviceInfo
import tr.trafy.kamera.data.model.SettingItem
import tr.trafy.kamera.data.model.SettingOption
import tr.trafy.kamera.data.settings.rememberCrashReportingPreference
import tr.trafy.kamera.data.settings.rememberGpsLoggingPreference
import tr.trafy.kamera.data.time.CamClockSync
import tr.trafy.kamera.ui.theme.ColorBackground
import tr.trafy.kamera.ui.theme.ColorDestructive
import tr.trafy.kamera.ui.theme.ColorDivider
import tr.trafy.kamera.ui.theme.ColorPrimary
import tr.trafy.kamera.ui.theme.ColorSurface
import tr.trafy.kamera.ui.theme.ColorTextPrimary
import tr.trafy.kamera.ui.theme.ColorTextSecondary
import tr.trafy.kamera.ui.viewmodel.ApnDialogState
import tr.trafy.kamera.ui.viewmodel.SettingsActionFeedback
import tr.trafy.kamera.ui.viewmodel.SettingsUiState
import tr.trafy.kamera.ui.viewmodel.SettingsViewModel
import tr.trafy.kamera.ui.viewmodel.WifiDialogState

@Composable
fun SettingsScreen(
    device: DeviceInfo?,
    onRawDump: () -> Unit = {},
    onVisionDebug: () -> Unit = {},
    onVisionDebugLive: () -> Unit = {},
    onVideoAiProcessing: () -> Unit = {},
    onCheckUpdates: () -> Unit = {},
    onReportProblem: () -> Unit = {},
    onMyReports: () -> Unit = {},
    appVersionName: String = "",
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = viewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val actionFeedback by viewModel.actionFeedback.collectAsStateWithLifecycle()
    val wifiDialog by viewModel.wifiDialog.collectAsStateWithLifecycle()
    val apnDialog by viewModel.apnDialog.collectAsStateWithLifecycle()
    val clockSyncedAt by viewModel.clockSyncedAt.collectAsStateWithLifecycle()
    val clockSyncing by viewModel.clockSyncing.collectAsStateWithLifecycle()

    // Trigger load when the screen appears with a connected device
    LaunchedEffect(device) {
        if (device != null) viewModel.load(device)
    }

    // Tell the camera to exit settings mode when leaving the screen
    DisposableEffect(device) {
        onDispose { viewModel.onLeave() }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(ColorBackground)
            .windowInsetsPadding(WindowInsets.statusBars)
    ) {
        // Header
        Text(
            text     = stringResource(R.string.settings_title),
            style    = MaterialTheme.typography.headlineMedium,
            color    = ColorTextPrimary,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)
        )

        when (val state = uiState) {
            is SettingsUiState.NotConnected -> NotConnectedContent(
                onCheckUpdates      = onCheckUpdates,
                onReportProblem     = onReportProblem,
                onMyReports         = onMyReports,
                onVisionDebug       = onVisionDebug,
                onVisionDebugLive   = onVisionDebugLive,
                onVideoAiProcessing = onVideoAiProcessing,
                versionName         = appVersionName,
            )

            is SettingsUiState.Loading -> LoadingContent()

            is SettingsUiState.Loaded -> SettingsList(
                items               = state.items,
                applying            = false,
                onSelect            = { key, value -> viewModel.apply(key, value) },
                onAction            = { key -> viewModel.triggerAction(key) },
                onWifiSettings      = viewModel::openWifiSettings,
                onApnDialog         = viewModel::openApnDialog,
                onRawDump           = onRawDump,
                onVisionDebug       = onVisionDebug,
                onVisionDebugLive   = onVisionDebugLive,
                onVideoAiProcessing = onVideoAiProcessing,
                onCheckUpdates      = onCheckUpdates,
                onReportProblem     = onReportProblem,
                onMyReports         = onMyReports,
                appVersionName      = appVersionName,
                currentDevice       = device,
                clockSyncedAt       = clockSyncedAt,
                clockSyncing        = clockSyncing,
                onSyncClock         = viewModel::syncClockNow,
            )

            is SettingsUiState.Applying -> SettingsList(
                items               = state.items,
                applying            = true,
                onSelect            = { _, _ -> },
                onAction            = { },
                onWifiSettings      = { },
                onApnDialog         = { },
                onRawDump           = onRawDump,
                onVisionDebug       = onVisionDebug,
                onVisionDebugLive   = onVisionDebugLive,
                onVideoAiProcessing = onVideoAiProcessing,
                onCheckUpdates      = onCheckUpdates,
                onReportProblem     = onReportProblem,
                onMyReports         = onMyReports,
                appVersionName      = appVersionName,
                currentDevice       = device,
                clockSyncedAt       = clockSyncedAt,
                clockSyncing        = clockSyncing,
                onSyncClock         = viewModel::syncClockNow,
            )

            is SettingsUiState.Error -> ErrorContent(
                onRetry = { if (device != null) viewModel.reload(device) }
            )
        }

        // Action result dialog (shown on top of whatever state the screen is in)
        actionFeedback?.let { feedback ->
            val message = when (feedback) {
                SettingsActionFeedback.FormatOk    -> stringResource(R.string.settings_feedback_format_ok)
                SettingsActionFeedback.FormatFailed -> stringResource(R.string.settings_feedback_format_failed)
                SettingsActionFeedback.ResetOk     -> stringResource(R.string.settings_feedback_reset_ok)
                SettingsActionFeedback.GenericOk   -> stringResource(R.string.settings_feedback_generic_ok)
                SettingsActionFeedback.GenericFail -> stringResource(R.string.settings_feedback_generic_fail)
                SettingsActionFeedback.NetworkUnavailable -> stringResource(R.string.settings_feedback_network_unavailable)
                SettingsActionFeedback.UnsupportedByCamera -> stringResource(R.string.settings_feedback_unsupported)
                SettingsActionFeedback.WifiSaved   -> stringResource(R.string.settings_feedback_wifi_saved)
                SettingsActionFeedback.ApnSaved    -> stringResource(R.string.settings_feedback_apn_saved)
                SettingsActionFeedback.ClockSetOk     -> stringResource(R.string.settings_feedback_clock_ok)
                SettingsActionFeedback.ClockSetFailed -> stringResource(R.string.settings_feedback_clock_failed)
                is SettingsActionFeedback.Raw         -> feedback.message
                is SettingsActionFeedback.AboutCamera -> feedback.message
            }
            val titleRes = when (feedback) {
                is SettingsActionFeedback.AboutCamera -> R.string.about_cam_dialog_title
                else                                  -> R.string.settings_result_title
            }
            AlertDialog(
                onDismissRequest = viewModel::clearActionFeedback,
                containerColor   = ColorSurface,
                title = {
                    Text(
                        text  = stringResource(titleRes),
                        style = MaterialTheme.typography.titleLarge,
                        color = ColorTextPrimary
                    )
                },
                text  = { Text(message, style = MaterialTheme.typography.bodyMedium, color = ColorTextSecondary) },
                confirmButton = {
                    TextButton(onClick = viewModel::clearActionFeedback) {
                        Text(
                            text  = stringResource(R.string.common_ok),
                            color = ColorPrimary
                        )
                    }
                }
            )
        }

        // Wi-Fi password dialog
        if (wifiDialog !is WifiDialogState.Hidden) {
            WifiPasswordDialog(
                state     = wifiDialog,
                onSave    = { ssid, pass -> viewModel.saveWifiPassword(ssid, pass) },
                onDismiss = viewModel::dismissWifiDialog
            )
        }

        // APN configuration dialog
        if (apnDialog !is ApnDialogState.Hidden) {
            ApnDialog(
                state     = apnDialog,
                onSave    = { apn, user, pass -> viewModel.saveApn(apn, user, pass) },
                onDismiss = viewModel::dismissApnDialog
            )
        }
    }
}

// ── State sub-screens ──────────────────────────────────────────────────────

@Composable
private fun NotConnectedContent(
    onCheckUpdates: () -> Unit,
    onReportProblem: () -> Unit,
    onMyReports: () -> Unit,
    onVisionDebug: () -> Unit,
    onVisionDebugLive: () -> Unit,
    onVideoAiProcessing: () -> Unit,
    versionName: String,
) {
    Box(
        modifier         = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            // Scrollable: with the update/report links, dev entries and the
            // GPS + crash toggles this column overflows small screens.
            modifier            = Modifier
                .verticalScroll(rememberScrollState())
                .padding(vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector        = Icons.Filled.Settings,
                contentDescription = null,
                tint               = ColorTextSecondary,
                modifier           = Modifier.size(52.dp)
            )
            Text(
                text      = stringResource(R.string.common_not_connected_title),
                style     = MaterialTheme.typography.titleLarge,
                color     = ColorTextPrimary,
                textAlign = TextAlign.Center
            )
            Text(
                text      = stringResource(R.string.settings_not_connected_body),
                style     = MaterialTheme.typography.bodyMedium,
                color     = ColorTextSecondary,
                textAlign = TextAlign.Center,
                modifier  = Modifier.padding(horizontal = 40.dp)
            )
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onCheckUpdates) {
                Text(
                    text  = stringResource(R.string.settings_check_updates),
                    color = ColorPrimary,
                )
            }
            if (versionName.isNotBlank()) {
                Text(
                    text  = stringResource(R.string.settings_version_fmt, versionName),
                    style = MaterialTheme.typography.bodySmall,
                    color = ColorTextSecondary,
                )
            }
            TextButton(onClick = onReportProblem) {
                Text(
                    text  = stringResource(R.string.settings_report_problem),
                    color = ColorPrimary,
                )
            }
            TextButton(onClick = onMyReports) {
                Text(
                    text  = stringResource(R.string.settings_my_reports),
                    color = ColorPrimary,
                )
            }
            if (BuildConfig.DEBUG) {
                TextButton(onClick = onVisionDebug) {
                    Text(
                        text  = stringResource(R.string.vision_debug_entry),
                        style = MaterialTheme.typography.bodySmall,
                        color = ColorTextSecondary,
                    )
                }
                TextButton(onClick = onVisionDebugLive) {
                    Text(
                        text  = stringResource(R.string.vision_debug_live_entry),
                        style = MaterialTheme.typography.bodySmall,
                        color = ColorTextSecondary,
                    )
                }
                TextButton(onClick = onVideoAiProcessing) {
                    Text(
                        text  = stringResource(R.string.video_ai_entry),
                        style = MaterialTheme.typography.bodySmall,
                        color = ColorTextSecondary,
                    )
                }
                // Crash-pipeline test hook: throws on the main thread so the
                // CrashHandler → pending_reports flow can be exercised end-to-end.
                TextButton(onClick = { throw RuntimeException("Force crash (debug test)") }) {
                    Text(
                        text  = stringResource(R.string.settings_force_crash),
                        style = MaterialTheme.typography.bodySmall,
                        color = ColorTextSecondary,
                    )
                }
                // Report-status test hook: runs the daily "your report was fixed"
                // check once in 10 s, so the notification can be tested in the background.
                val ctx = androidx.compose.ui.platform.LocalContext.current
                TextButton(onClick = { tr.trafy.kamera.data.report.ReportStatusWorker.runOnceForDebug(ctx) }) {
                    Text(
                        text  = stringResource(R.string.settings_report_status_check_dev),
                        style = MaterialTheme.typography.bodySmall,
                        color = ColorTextSecondary,
                    )
                }
            }
            // GPS logging — phone-side, not cam-specific, so it's visible
            // even when no cam is connected. fillMaxWidth ensures the Card
            // stretches edge-to-edge instead of wrapping to the column's
            // centered intrinsic width.
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GpsLoggingRow()
                CrashReportingRow()
            }
        }
    }
}

/**
 * Phone-side GPS-logger toggle, rendered as a single inline row in the
 * same Card style as [SettingsCard] so it visually belongs to the
 * regular settings menu.
 *
 * Storage: `filesDir/gps_logs/YYYY-MM-DD.ndjson` — app-private, persists
 * across launches, swept after 30 days on each foreground transition.
 * No explicit "clear" button exposed; the retention sweep + app
 * uninstall are the only two ways a row leaves disk.
 *
 * Phone is the only source: every Trafy chipset we explored either lacks
 * a per-clip GPS retrieval path or reboots on the wire-level probe.
 */
/**
 * Date and Time: the cam's clock is set from the phone's at every connect
 * ([CamClockSync]); this row says so, shows when it last worked on this
 * connection and sets it again on demand. Users looked for a date/time item in
 * the cam's own settings and found none (report #50, Trafy Uno).
 */
@Composable
private fun CameraClockRow(
    syncedAt: Long?,
    syncing: Boolean,
    enabled: Boolean,
    onSetNow: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val status = if (syncedAt != null) {
        stringResource(
            R.string.settings_clock_last_set_fmt,
            android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(syncedAt)),
        )
    } else {
        stringResource(R.string.settings_clock_not_set)
    }
    Column {
        Text(
            text     = stringResource(R.string.settings_section_clock),
            style    = MaterialTheme.typography.labelLarge,
            color    = ColorTextSecondary,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
        )
        Card(
            shape     = RoundedCornerShape(16.dp),
            colors    = CardDefaults.cardColors(containerColor = ColorSurface),
            elevation = CardDefaults.cardElevation(0.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                Text(
                    text  = stringResource(R.string.settings_clock_title),
                    style = MaterialTheme.typography.bodyLarge,
                    color = ColorTextPrimary,
                )
                Text(
                    text     = stringResource(R.string.settings_clock_description),
                    style    = MaterialTheme.typography.bodySmall,
                    color    = ColorTextSecondary,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Row(
                    modifier              = Modifier.fillMaxWidth().padding(top = 8.dp),
                    verticalAlignment     = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text     = status,
                        style    = MaterialTheme.typography.bodySmall,
                        color    = ColorTextSecondary,
                        modifier = Modifier.weight(1f).padding(end = 12.dp),
                    )
                    if (syncing) {
                        CircularProgressIndicator(
                            color       = ColorPrimary,
                            strokeWidth = 2.dp,
                            modifier    = Modifier.padding(horizontal = 12.dp).size(20.dp),
                        )
                    } else {
                        TextButton(onClick = onSetNow, enabled = enabled) {
                            Text(
                                text  = stringResource(R.string.settings_clock_set_now),
                                color = ColorPrimary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GpsLoggingRow() {
    val (enabled, setEnabled) = rememberGpsLoggingPreference()
    // Mirrors [AppUpdateCard]'s "labelLarge header + Card with one row" shape
    // so this section reads as a peer of the App-updates section rather than
    // a floating card.
    Column {
        Text(
            text     = stringResource(R.string.settings_section_gps),
            style    = MaterialTheme.typography.labelLarge,
            color    = ColorTextSecondary,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
        )
        Card(
            shape     = RoundedCornerShape(16.dp),
            colors    = CardDefaults.cardColors(containerColor = ColorSurface),
            elevation = CardDefaults.cardElevation(0.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment     = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                ) {
                    Text(
                        text  = stringResource(R.string.settings_gps_log_title),
                        style = MaterialTheme.typography.bodyLarge,
                        color = ColorTextPrimary,
                    )
                    Text(
                        text     = stringResource(R.string.settings_gps_log_description),
                        style    = MaterialTheme.typography.bodySmall,
                        color    = ColorTextSecondary,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Switch(
                    checked         = enabled,
                    onCheckedChange = setEnabled,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor     = ColorPrimary,
                        checkedTrackColor     = ColorPrimary.copy(alpha = 0.4f),
                        uncheckedThumbColor   = ColorTextSecondary,
                        // Tune the off-state so it harmonizes with ColorSurface
                        // instead of falling back to Material's grey default.
                        uncheckedTrackColor   = ColorDivider,
                        uncheckedBorderColor  = androidx.compose.ui.graphics.Color.Transparent,
                    ),
                )
            }
        }
    }
}

/**
 * Crash-report toggle (default ON, opt-out), same inline-Card shape as
 * [GpsLoggingRow]. Crashes are queued to `filesDir/pending_reports/` by
 * `CrashHandler` and uploaded on the next launch with internet — the
 * description makes clear that no location data is ever included.
 */
@Composable
private fun CrashReportingRow() {
    val (enabled, setEnabled) = rememberCrashReportingPreference()
    Column {
        Text(
            text     = stringResource(R.string.settings_section_diagnostics),
            style    = MaterialTheme.typography.labelLarge,
            color    = ColorTextSecondary,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
        )
        Card(
            shape     = RoundedCornerShape(16.dp),
            colors    = CardDefaults.cardColors(containerColor = ColorSurface),
            elevation = CardDefaults.cardElevation(0.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment     = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                ) {
                    Text(
                        text  = stringResource(R.string.settings_crash_reporting_title),
                        style = MaterialTheme.typography.bodyLarge,
                        color = ColorTextPrimary,
                    )
                    Text(
                        text     = stringResource(R.string.settings_crash_reporting_description),
                        style    = MaterialTheme.typography.bodySmall,
                        color    = ColorTextSecondary,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Switch(
                    checked         = enabled,
                    onCheckedChange = setEnabled,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor     = ColorPrimary,
                        checkedTrackColor     = ColorPrimary.copy(alpha = 0.4f),
                        uncheckedThumbColor   = ColorTextSecondary,
                        // Same off-state tuning as [GpsLoggingRow] so the two
                        // toggles read as one family.
                        uncheckedTrackColor   = ColorDivider,
                        uncheckedBorderColor  = androidx.compose.ui.graphics.Color.Transparent,
                    ),
                )
            }
        }
    }
}

@Composable
private fun LoadingContent() {
    Box(
        modifier         = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            CircularProgressIndicator(color = ColorPrimary)
            Text(
                text  = stringResource(R.string.settings_loading),
                style = MaterialTheme.typography.bodyMedium,
                color = ColorTextSecondary
            )
        }
    }
}

@Composable
private fun ErrorContent(onRetry: () -> Unit) {
    Box(
        modifier         = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier            = Modifier.padding(horizontal = 32.dp)
        ) {
            Text(
                text      = stringResource(R.string.settings_load_failed),
                style     = MaterialTheme.typography.bodyLarge,
                color     = ColorTextPrimary,
                textAlign = TextAlign.Center
            )
            Button(
                onClick  = onRetry,
                shape    = RoundedCornerShape(12.dp),
                colors   = ButtonDefaults.buttonColors(containerColor = ColorPrimary)
            ) {
                Text(
                    text  = stringResource(R.string.common_retry),
                    color = ColorTextPrimary
                )
            }
        }
    }
}

// ── Settings list ──────────────────────────────────────────────────────────

private val DESTRUCTIVE_KEYS = setOf("format", "reset.cgi?")

@Composable
private fun SettingsList(
    items: List<SettingItem>,
    applying: Boolean,
    onSelect: (key: String, value: String) -> Unit,
    onAction: (key: String) -> Unit,
    onWifiSettings: () -> Unit,
    onApnDialog: () -> Unit,
    onRawDump: () -> Unit,
    onVisionDebug: () -> Unit,
    onVisionDebugLive: () -> Unit,
    onVideoAiProcessing: () -> Unit,
    onCheckUpdates: () -> Unit,
    onReportProblem: () -> Unit,
    onMyReports: () -> Unit,
    appVersionName: String,
    currentDevice: tr.trafy.kamera.data.model.DeviceInfo? = null,
    clockSyncedAt: Long? = null,
    clockSyncing: Boolean = false,
    onSyncClock: () -> Unit = {},
) {
    var pendingItem by remember { mutableStateOf<SettingItem?>(null) }
    var pendingDestructive by remember { mutableStateOf<SettingItem?>(null) }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            contentPadding      = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            // Group all items into a single card (matches existing Settings style)
            item {
                Spacer(Modifier.height(4.dp))
            }
            item {
                SettingsCard(
                    items    = items,
                    enabled  = !applying,
                    onTap    = { item ->
                        when {
                            item.options.isNotEmpty()       -> pendingItem = item
                            item.key in DESTRUCTIVE_KEYS    -> pendingDestructive = item
                            item.key == "getwifi.cgi?"     -> onWifiSettings()
                            item.key == "allwinner_apn"    -> onApnDialog()
                            else                            -> onAction(item.key)
                        }
                    }
                )
            }
            // The cam's clock is set from the phone at every connect; none of
            // the cams has a date/time menu item of its own (report #50).
            if (currentDevice != null && CamClockSync.isSupported(currentDevice.protocol)) {
                item {
                    CameraClockRow(
                        syncedAt = clockSyncedAt,
                        syncing  = clockSyncing,
                        enabled  = !applying,
                        onSetNow = onSyncClock,
                    )
                }
            }
            // Phone-side GPS toggle — same Card styling as [SettingsCard] so
            // it reads as the trailing row of the main settings grouping.
            item { GpsLoggingRow() }
            // Crash-report opt-out — phone-side too, same treatment.
            item { CrashReportingRow() }
            item {
                AppUpdateCard(
                    versionName    = appVersionName,
                    onCheckUpdates = onCheckUpdates,
                    enabled        = !applying,
                )
            }
            item {
                TextButton(
                    onClick  = onReportProblem,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text  = stringResource(R.string.settings_report_problem),
                        color = ColorPrimary
                    )
                }
            }
            item {
                TextButton(
                    onClick  = onMyReports,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text  = stringResource(R.string.settings_my_reports),
                        color = ColorPrimary
                    )
                }
            }
            item {
                TextButton(
                    onClick  = onRawDump,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text  = stringResource(R.string.settings_raw_dump_button),
                        style = MaterialTheme.typography.bodySmall,
                        color = ColorTextSecondary
                    )
                }
            }
            if (BuildConfig.DEBUG) {
                item {
                    TextButton(
                        onClick  = onVisionDebug,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text  = stringResource(R.string.vision_debug_entry),
                            style = MaterialTheme.typography.bodySmall,
                            color = ColorTextSecondary
                        )
                    }
                }
                item {
                    TextButton(
                        onClick  = onVisionDebugLive,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text  = stringResource(R.string.vision_debug_live_entry),
                            style = MaterialTheme.typography.bodySmall,
                            color = ColorTextSecondary
                        )
                    }
                }
                item {
                    TextButton(
                        onClick  = onVideoAiProcessing,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text  = stringResource(R.string.video_ai_entry),
                            style = MaterialTheme.typography.bodySmall,
                            color = ColorTextSecondary
                        )
                    }
                }
                item {
                    // Crash-pipeline test hook — see NotConnectedContent's twin.
                    TextButton(
                        onClick  = { throw RuntimeException("Force crash (debug test)") },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text  = stringResource(R.string.settings_force_crash),
                            style = MaterialTheme.typography.bodySmall,
                            color = ColorTextSecondary
                        )
                    }
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    TextButton(
                        onClick  = { tr.trafy.kamera.data.report.ReportStatusWorker.runOnceForDebug(ctx) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text  = stringResource(R.string.settings_report_status_check_dev),
                            style = MaterialTheme.typography.bodySmall,
                            color = ColorTextSecondary
                        )
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }

        // Applying overlay
        if (applying) {
            Box(
                modifier         = Modifier
                    .fillMaxSize()
                    .background(ColorBackground.copy(alpha = 0.6f)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(color = ColorPrimary)
                    Text(
                        text  = stringResource(R.string.settings_applying),
                        style = MaterialTheme.typography.bodyMedium,
                        color = ColorTextPrimary
                    )
                }
            }
        }
    }

    // Option picker dialog
    pendingItem?.let { item ->
        OptionPickerDialog(
            item      = item,
            onDismiss = { pendingItem = null },
            onConfirm = { option ->
                pendingItem = null
                onSelect(item.key, option.value)
            }
        )
    }

    // Destructive action confirmation dialog
    pendingDestructive?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingDestructive = null },
            containerColor   = ColorSurface,
            title = {
                Text(item.title, style = MaterialTheme.typography.titleLarge, color = ColorTextPrimary)
            },
            text = {
                Text(
                    text  = stringResource(R.string.settings_destructive_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ColorTextSecondary
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onAction(item.key)
                    pendingDestructive = null
                }) {
                    Text(
                        text  = stringResource(R.string.common_confirm),
                        color = ColorDestructive
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDestructive = null }) {
                    Text(
                        text  = stringResource(R.string.common_cancel),
                        color = ColorTextSecondary
                    )
                }
            }
        )
    }
}

@Composable
private fun SettingsCard(
    items: List<SettingItem>,
    enabled: Boolean,
    onTap: (SettingItem) -> Unit,
) {
    Card(
        shape     = RoundedCornerShape(16.dp),
        colors    = CardDefaults.cardColors(containerColor = ColorSurface),
        elevation = CardDefaults.cardElevation(0.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            itemsIndexed(items) { index, item ->
                SettingRow(
                    item    = item,
                    enabled = enabled,
                    onTap   = { onTap(item) }
                )
                if (index < items.lastIndex) {
                    HorizontalDivider(
                        color     = ColorDivider,
                        thickness = 0.5.dp,
                        modifier  = Modifier.padding(start = 16.dp)
                    )
                }
            }
        }
    }
}

// Column-compatible itemsIndexed (LazyColumn's version can't be used inside a Card/Column)
@Composable
private fun itemsIndexed(
    items: List<SettingItem>,
    content: @Composable (Int, SettingItem) -> Unit,
) {
    items.forEachIndexed { index, item -> content(index, item) }
}

@Composable
private fun AppUpdateCard(
    versionName: String,
    onCheckUpdates: () -> Unit,
    enabled: Boolean,
) {
    Column {
        Text(
            text     = stringResource(R.string.settings_section_app),
            style    = MaterialTheme.typography.labelLarge,
            color    = ColorTextSecondary,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
        )
        Card(
            shape     = RoundedCornerShape(16.dp),
            colors    = CardDefaults.cardColors(containerColor = ColorSurface),
            elevation = CardDefaults.cardElevation(0.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = enabled, onClick = onCheckUpdates)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text  = stringResource(R.string.settings_check_updates),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (enabled) ColorTextPrimary else ColorTextSecondary,
                    )
                    if (versionName.isNotBlank()) {
                        Text(
                            text  = stringResource(R.string.settings_version_fmt, versionName),
                            style = MaterialTheme.typography.bodySmall,
                            color = ColorTextSecondary,
                        )
                    }
                }
                Icon(
                    imageVector        = Icons.Filled.ChevronRight,
                    contentDescription = null,
                    tint               = ColorTextSecondary,
                    modifier           = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun SettingRow(
    item: SettingItem,
    enabled: Boolean,
    onTap: () -> Unit,
) {
    val isInfo   = item.key.endsWith("__info") || item.key.endsWith("__ro")
    val isAction = !isInfo && item.options.isEmpty()
    Row(
        modifier          = Modifier
            .fillMaxWidth()
            .then(if (isInfo) Modifier else Modifier.clickable(enabled = enabled, onClick = onTap))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        ) {
            Text(
                text  = item.title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) ColorTextPrimary else ColorTextSecondary,
            )
            item.description?.takeIf { it.isNotBlank() }?.let { desc ->
                Text(
                    text     = desc,
                    style    = MaterialTheme.typography.bodySmall,
                    color    = ColorTextSecondary,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (isInfo) {
            val value = item.currentValueLabel.ifEmpty { item.currentValue }
            Text(
                text  = value,
                style = MaterialTheme.typography.bodyMedium,
                color = ColorTextSecondary
            )
            if (item.key == "imei__info") {
                val clipboard = LocalClipboardManager.current
                IconButton(
                    onClick  = { clipboard.setText(AnnotatedString(value)) },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector        = Icons.Filled.ContentCopy,
                        contentDescription = stringResource(R.string.settings_imei_copy_cd),
                        tint               = ColorTextSecondary,
                        modifier           = Modifier.size(16.dp)
                    )
                }
            }
        } else if (isAction) {
            Icon(
                imageVector        = Icons.Filled.ChevronRight,
                contentDescription = null,
                tint               = ColorTextSecondary,
                modifier           = Modifier.size(20.dp)
            )
        } else {
            Text(
                text  = item.currentValueLabel.ifEmpty { item.currentValue },
                style = MaterialTheme.typography.bodyMedium,
                color = ColorPrimary
            )
        }
    }
}

// ── Option picker dialog ───────────────────────────────────────────────────

@Composable
private fun OptionPickerDialog(
    item: SettingItem,
    onDismiss: () -> Unit,
    onConfirm: (SettingOption) -> Unit,
) {
    var selected by remember { mutableStateOf(item.currentValue) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor   = ColorSurface,
        title            = {
            Text(
                text  = item.title,
                style = MaterialTheme.typography.titleLarge,
                color = ColorTextPrimary
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                item.options.forEach { option ->
                    OptionRow(
                        label      = option.label,
                        isSelected = option.value == selected,
                        onClick    = { selected = option.value }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val chosen = item.options.find { it.value == selected }
                    if (chosen != null) onConfirm(chosen)
                }
            ) {
                Text(
                    text  = stringResource(R.string.common_apply),
                    color = ColorPrimary
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text  = stringResource(R.string.common_cancel),
                    color = ColorTextSecondary
                )
            }
        }
    )
}

// ── Wi-Fi password dialog ──────────────────────────────────────────────────

@Composable
private fun WifiPasswordDialog(
    state: WifiDialogState,
    onSave: (ssid: String, password: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val isLoading = state is WifiDialogState.Loading || state is WifiDialogState.Saving
    val isError   = state is WifiDialogState.Error

    // Only re-initialize from camera data when the Loaded state first arrives.
    // Re-keying on the original cam-supplied ssid means switching cams
    // refreshes the field, but local edits don't get clobbered while the
    // dialog stays open.
    val loadedState = state as? WifiDialogState.Loaded
    var ssid         by remember(loadedState?.ssid) {
        mutableStateOf(loadedState?.ssid ?: "")
    }
    var password     by remember(loadedState?.ssid) {
        mutableStateOf(loadedState?.password ?: "")
    }
    var showPassword by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!isLoading) onDismiss() },
        containerColor   = ColorSurface,
        title = {
            Text(
                text  = stringResource(R.string.settings_wifi_dialog_title),
                style = MaterialTheme.typography.titleLarge,
                color = ColorTextPrimary
            )
        },
        text = {
            when {
                isLoading -> {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = ColorPrimary, modifier = Modifier.size(32.dp))
                    }
                }
                isError -> {
                    Text(
                        text  = stringResource(R.string.settings_wifi_dialog_error),
                        style = MaterialTheme.typography.bodyMedium,
                        color = ColorTextSecondary
                    )
                }
                else -> {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(
                            value         = ssid,
                            onValueChange = { ssid = it },
                            singleLine    = true,
                            label         = {
                                Text(
                                    text  = stringResource(R.string.settings_wifi_ssid_label),
                                    color = ColorTextSecondary
                                )
                            },
                            modifier      = Modifier.fillMaxWidth(),
                            colors        = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor   = ColorPrimary,
                                unfocusedBorderColor = ColorTextSecondary,
                                focusedTextColor     = ColorTextPrimary,
                                unfocusedTextColor   = ColorTextPrimary,
                            )
                        )
                        OutlinedTextField(
                            value         = password,
                            onValueChange = { password = it },
                            label         = {
                                Text(
                                    text  = stringResource(R.string.settings_wifi_password_label),
                                    color = ColorTextSecondary
                                )
                            },
                            singleLine    = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = if (showPassword) VisualTransformation.None
                                                   else PasswordVisualTransformation(),
                            trailingIcon  = {
                                IconButton(onClick = { showPassword = !showPassword }) {
                                    Icon(
                                        imageVector = if (showPassword) Icons.Filled.VisibilityOff
                                                      else Icons.Filled.Visibility,
                                        contentDescription = stringResource(
                                            if (showPassword) R.string.common_password_hide_cd
                                            else R.string.common_password_show_cd
                                        ),
                                        tint = ColorTextSecondary
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors   = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor   = ColorPrimary,
                                unfocusedBorderColor = ColorTextSecondary,
                                focusedTextColor     = ColorTextPrimary,
                                unfocusedTextColor   = ColorTextPrimary,
                            )
                        )
                        Text(
                            text  = stringResource(R.string.settings_wifi_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = ColorTextSecondary
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (!isError) {
                TextButton(
                    onClick  = { if (!isLoading) onSave(ssid, password) },
                    enabled  = !isLoading && password.length >= 8 && ssid.isNotBlank()
                ) {
                    Text(
                        text  = stringResource(R.string.common_save),
                        color = ColorPrimary
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { if (!isLoading) onDismiss() }) {
                Text(
                    text  = stringResource(R.string.common_cancel),
                    color = ColorTextSecondary
                )
            }
        }
    )
}

// ── APN configuration dialog ───────────────────────────────────────────────

@Composable
private fun ApnDialog(
    state: ApnDialogState,
    onSave: (apn: String, user: String, password: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val isSaving = state is ApnDialogState.Saving
    val isError  = state is ApnDialogState.Error

    val loadedState = state as? ApnDialogState.Loaded
    var apn      by remember(loadedState) { mutableStateOf(loadedState?.apn ?: "") }
    var user     by remember(loadedState) { mutableStateOf(loadedState?.user ?: "") }
    var password by remember(loadedState) { mutableStateOf(loadedState?.password ?: "") }

    AlertDialog(
        onDismissRequest = { if (!isSaving) onDismiss() },
        containerColor   = ColorSurface,
        title = {
            Text(
                text  = stringResource(R.string.settings_apn_dialog_title),
                style = MaterialTheme.typography.titleLarge,
                color = ColorTextPrimary
            )
        },
        text = {
            when {
                isSaving -> {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = ColorPrimary, modifier = Modifier.size(32.dp))
                    }
                }
                isError -> {
                    Text(
                        text  = stringResource(R.string.settings_apn_dialog_error),
                        style = MaterialTheme.typography.bodyMedium,
                        color = ColorTextSecondary
                    )
                }
                else -> {
                    val fieldColors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor   = ColorPrimary,
                        unfocusedBorderColor = ColorTextSecondary,
                        focusedTextColor     = ColorTextPrimary,
                        unfocusedTextColor   = ColorTextPrimary,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(
                            value         = apn,
                            onValueChange = { apn = it },
                            label         = {
                                Text(
                                    text  = stringResource(R.string.settings_apn_label),
                                    color = ColorTextSecondary
                                )
                            },
                            singleLine    = true,
                            modifier      = Modifier.fillMaxWidth(),
                            colors        = fieldColors,
                        )
                        OutlinedTextField(
                            value         = user,
                            onValueChange = { user = it },
                            label         = {
                                Text(
                                    text  = stringResource(R.string.settings_apn_user_label),
                                    color = ColorTextSecondary
                                )
                            },
                            singleLine    = true,
                            modifier      = Modifier.fillMaxWidth(),
                            colors        = fieldColors,
                        )
                        OutlinedTextField(
                            value         = password,
                            onValueChange = { password = it },
                            label         = {
                                Text(
                                    text  = stringResource(R.string.settings_apn_password_label),
                                    color = ColorTextSecondary
                                )
                            },
                            singleLine    = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = PasswordVisualTransformation(),
                            modifier      = Modifier.fillMaxWidth(),
                            colors        = fieldColors,
                        )
                        Text(
                            text  = stringResource(R.string.settings_apn_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = ColorTextSecondary
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (!isError) {
                TextButton(
                    onClick  = { if (!isSaving) onSave(apn, user, password) },
                    enabled  = !isSaving
                ) {
                    Text(
                        text  = stringResource(R.string.common_save),
                        color = ColorPrimary
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { if (!isSaving) onDismiss() }) {
                Text(
                    text  = stringResource(R.string.common_cancel),
                    color = ColorTextSecondary
                )
            }
        }
    )
}

@Composable
private fun OptionRow(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier          = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text  = label,
            style = MaterialTheme.typography.bodyLarge,
            color = if (isSelected) ColorPrimary else ColorTextPrimary,
        )
        if (isSelected) {
            Icon(
                imageVector        = Icons.Filled.CheckCircle,
                contentDescription = stringResource(R.string.common_selected_cd),
                tint               = ColorPrimary,
                modifier           = Modifier.size(20.dp)
            )
        }
    }
}

