package tr.trafy.kamera.ui.viewmodel

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import tr.trafy.kamera.data.report.ReportStatusService
import tr.trafy.kamera.data.report.ReportStatusWorker
import tr.trafy.kamera.data.report.ReportTracker

/**
 * "Your report was fixed": the tracked reports, their unread news (top-right
 * bell on Home) and the one-time notification-permission question asked
 * after a report is sent.
 */
class ReportStatusViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application

    val records: StateFlow<List<ReportTracker.Record>> = ReportTracker.records

    val news: StateFlow<List<ReportTracker.Record>> = ReportTracker.records
        .map { list -> list.filter { it.hasNews } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init {
        viewModelScope.launch { ReportTracker.load(app) }
    }

    /** On launch / resume: at most every 6 h (enforced in the service). */
    fun refresh(force: Boolean = false) {
        viewModelScope.launch {
            val news = ReportStatusService.refresh(app, force)
            // The bell announces it while the app is open; don't post a system
            // notification for the same news later.
            ReportTracker.markNotified(app, news.map { it.id })
            if (ReportTracker.records.value.isNotEmpty()) ReportStatusWorker.schedule(app)
        }
    }

    /** A report was just sent: start tracking it in the background too. */
    fun onReportSent() {
        ReportStatusWorker.schedule(app)
    }

    fun markSeen(ids: Collection<String>) {
        ReportTracker.markSeen(app, ids)
        viewModelScope.launch { ReportStatusService.syncSeen(app) }
    }

    // ── Notification permission (Android 13+), asked once after a report ──

    private val prefs get() = app.getSharedPreferences("report_status", Context.MODE_PRIVATE)

    fun shouldAskNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return false
        return !prefs.getBoolean(KEY_ASKED, false)
    }

    fun markNotificationPermissionAsked() {
        prefs.edit().putBoolean(KEY_ASKED, true).apply()
    }

    private companion object {
        const val KEY_ASKED = "notification_permission_asked"
    }
}
