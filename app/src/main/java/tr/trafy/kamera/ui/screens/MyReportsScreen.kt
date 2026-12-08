package tr.trafy.kamera.ui.screens

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tr.trafy.kamera.R
import tr.trafy.kamera.data.report.ReportNews
import tr.trafy.kamera.data.report.ReportTracker
import tr.trafy.kamera.ui.components.TrafyTopBar
import tr.trafy.kamera.ui.theme.ColorBackground
import tr.trafy.kamera.ui.theme.ColorPrimary
import tr.trafy.kamera.ui.theme.ColorSurface
import tr.trafy.kamera.ui.theme.ColorTextPrimary
import tr.trafy.kamera.ui.theme.ColorTextSecondary
import tr.trafy.kamera.ui.viewmodel.ReportStatusViewModel
import java.text.DateFormat
import java.util.Date

/** "Geri bildirimlerim": every report this install sent, with its status as icon + text. */
@Composable
fun MyReportsScreen(
    onBack: () -> Unit,
    viewModel: ReportStatusViewModel,
) {
    val records by viewModel.records.collectAsStateWithLifecycle()
    val news by viewModel.news.collectAsStateWithLifecycle()
    // News shown on this screen counts as read once the user leaves it.
    val shownNews = remember { mutableSetOf<String>() }
    shownNews += news.map { it.id }
    // The user is looking: ask now (the service still waits a minute between checks).
    LaunchedEffect(Unit) { viewModel.refresh(force = true) }
    DisposableEffect(Unit) { onDispose { viewModel.markSeen(shownNews.toSet()) } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ColorBackground)
            .windowInsetsPadding(WindowInsets.statusBars),
    ) {
        TrafyTopBar(title = stringResource(R.string.my_reports_title), onBack = onBack)
        if (records.isEmpty()) {
            Text(
                text = stringResource(R.string.my_reports_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = ColorTextSecondary,
                modifier = Modifier.padding(20.dp),
            )
        } else {
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(records, key = { it.id }) { r -> ReportRow(r, isNew = r.id in shownNews) }
            }
        }
    }
}

@Composable
private fun ReportRow(r: ReportTracker.Record, isNew: Boolean) {
    val (icon, statusText) = statusLine(r)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(ColorSurface, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = r.title.ifBlank { stringResource(typeLabel(r.type)) },
            style = MaterialTheme.typography.bodyLarge,
            color = ColorTextPrimary,
            maxLines = 2,
        )
        Text(
            text = stringResource(R.string.my_reports_sent_fmt, stringResource(typeLabel(r.type)),
                DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(r.sentAt))),
            style = MaterialTheme.typography.bodySmall,
            color = ColorTextSecondary,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = ColorTextPrimary, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = statusText + if (isNew) " · " + stringResource(R.string.my_reports_new) else "",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isNew) FontWeight.SemiBold else FontWeight.Normal,
                color = ColorTextPrimary,
            )
        }
        r.message?.let {
            Text(text = it, style = MaterialTheme.typography.bodyMedium, color = ColorTextSecondary)
        }
        FixActions(r)
    }
}

/** Status shown as icon + text (never colour alone). */
@Composable
private fun statusLine(r: ReportTracker.Record): Pair<ImageVector, String> = when {
    ReportNews.canUpdate(r)    -> Icons.Filled.SystemUpdate to stringResource(R.string.my_reports_status_ready, r.fixedInVersion ?: "")
    ReportNews.isFixPending(r) -> Icons.Filled.Schedule to stringResource(R.string.my_reports_status_coming, r.fixedInVersion ?: "")
    r.status == "resolved"     -> Icons.Filled.CheckCircle to stringResource(R.string.my_reports_status_resolved)
    r.status == "wont_fix"     -> Icons.Filled.Info to stringResource(R.string.my_reports_status_wont_fix)
    r.status == "in_progress" && r.duplicate -> Icons.Filled.Search to stringResource(R.string.my_reports_status_duplicate)
    r.status == "in_progress"  -> Icons.Filled.Search to stringResource(R.string.my_reports_status_in_progress)
    else                       -> Icons.Filled.Inbox to stringResource(R.string.my_reports_status_received)
}

private fun typeLabel(type: String): Int = when (type) {
    "bug"         -> R.string.report_type_bug
    "improvement" -> R.string.report_type_improvement
    "suggestion"  -> R.string.report_type_suggestion
    else          -> R.string.report_type_other
}

/**
 * Small top-right indicator on Home when a report has unread news: a bell
 * with the count (icon + number, not a coloured dot). Compact so it sits
 * beside the title without pushing the page down.
 */
@Composable
fun ReportNewsBell(count: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.report_news_bell, count)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .background(ColorSurface, RoundedCornerShape(50))
            .clickable(onClickLabel = label, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = label }
            .padding(horizontal = 9.dp, vertical = 5.dp),
    ) {
        Icon(Icons.Filled.Notifications, contentDescription = null, tint = ColorPrimary, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = ColorTextPrimary,
        )
    }
}

/** The news behind the bell: one entry per report, with "update" when the fix isn't installed yet. */
@Composable
fun ReportNewsDialog(
    news: List<ReportTracker.Record>,
    onDismiss: () -> Unit,
    onOpenAll: () -> Unit,
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ColorSurface,
        title = { Text(stringResource(R.string.report_news_dialog_title), color = ColorTextPrimary) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
            ) {
                news.forEach { r ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(statusLine(r).first, contentDescription = null, tint = ColorTextPrimary, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(ReportNews.title(context, r), fontWeight = FontWeight.SemiBold, color = ColorTextPrimary)
                        }
                        if (r.title.isNotBlank()) {
                            Text("“${r.title}”", style = MaterialTheme.typography.bodySmall, color = ColorTextSecondary, maxLines = 2)
                        }
                        r.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = ColorTextPrimary) }
                        FixActions(r)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.report_news_ok), color = ColorPrimary) }
        },
        dismissButton = {
            TextButton(onClick = onOpenAll) { Text(stringResource(R.string.report_news_all), color = ColorPrimary) }
        },
    )
}

/**
 * Under a fixed report: "update" only once the fixing version is live in the
 * store; until then, a line saying we'll tell the user when it is.
 */
@Composable
private fun FixActions(r: ReportTracker.Record) {
    val context = LocalContext.current
    when {
        ReportNews.canUpdate(r) -> TextButton(onClick = { openPlayStore(context) }) {
            Text(stringResource(R.string.report_news_update_button), color = ColorPrimary)
        }
        ReportNews.isFixPending(r) -> Text(
            text = stringResource(R.string.report_news_will_notify),
            style = MaterialTheme.typography.bodySmall,
            color = ColorTextSecondary,
        )
    }
}

fun openPlayStore(context: Context) {
    val flags = Intent.FLAG_ACTIVITY_NEW_TASK
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${context.packageName}")).addFlags(flags))
    } catch (_: ActivityNotFoundException) {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=${context.packageName}")).addFlags(flags)
        )
    }
}
