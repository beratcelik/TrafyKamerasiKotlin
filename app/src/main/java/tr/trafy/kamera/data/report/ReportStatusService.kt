package tr.trafy.kamera.data.report

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tr.trafy.kamera.BuildConfig
import tr.trafy.kamera.MainActivity
import tr.trafy.kamera.R

/**
 * Asks the server what happened to the reports this install delivered
 * (`POST /api/app/reports/status`) and tells it which news the user opened
 * (`/reports/seen`). There is no push: the app pulls when it comes to the
 * foreground (at most every [MIN_INTERVAL_MS]) and once a day from
 * [ReportStatusWorker]. Requests go out over the internet network, as
 * report uploads do, because the phone is usually on the cam's Wi-Fi.
 */
object ReportStatusService {

    private const val TAG = "Trafy.ReportStatus"
    private const val MIN_INTERVAL_MS = 6L * 60 * 60 * 1000
    /** Even a forced check (list opened, daily worker, notification tap) waits this long. */
    private const val MIN_FORCED_INTERVAL_MS = 60L * 1000
    private const val MAX_IDS = 25
    private val mutex = Mutex()

    private fun endpoint(context: Context, path: String) =
        ReportRepository(context).reportsUrl.trimEnd('/') + "/" + path

    /**
     * Refreshes the tracked reports from the server unless the last check was
     * under 6 h ago. [force] (the user opened the list, the daily worker, a
     * notification tap) only waits a minute. Returns the records with unread news.
     */
    suspend fun refresh(context: Context, force: Boolean = false): List<ReportTracker.Record> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val records = ReportTracker.load(context)
                if (records.isEmpty()) return@withLock emptyList()
                syncSeenLocked(context)
                val now = System.currentTimeMillis()
                val since = now - ReportTracker.lastCheckedAt(context)
                if (since >= (if (force) MIN_FORCED_INTERVAL_MS else MIN_INTERVAL_MS)) {
                    // Reports that can still change, or have unread news, first.
                    val ids = records
                        .sortedBy { if (it.status in FINAL && !it.hasNews) 1 else 0 }
                        .take(MAX_IDS).map { it.id }
                    val body = JSONObject().put("ids", JSONArray(ids)).toString()
                    val resp = ReportHttpClient.postForBody(context, endpoint(context, "status"), body)
                    if (resp != null && resp.first in 200..299) {
                        val rows = runCatching {
                            val arr = JSONObject(resp.second ?: "{}").optJSONArray("reports") ?: JSONArray()
                            (0 until arr.length()).map { arr.getJSONObject(it) }
                        }.getOrDefault(emptyList())
                        ReportTracker.applyServerStatus(context, rows, now)
                        Log.i(TAG, "refresh: ${ids.size} asked, ${rows.size} known")
                    } else {
                        Log.d(TAG, "refresh: no answer (HTTP ${resp?.first}), retry next window")
                    }
                }
                ReportTracker.records.value.filter { it.hasNews }
            }
        }

    /** Pushes pending "seen" marks to the server; safe to call any time. */
    suspend fun syncSeen(context: Context) = withContext(Dispatchers.IO) {
        mutex.withLock { syncSeenLocked(context) }
    }

    private suspend fun syncSeenLocked(context: Context) {
        val pending = ReportTracker.load(context).filter { !it.seenSynced }.map { it.id }.take(MAX_IDS)
        if (pending.isEmpty()) return
        val body = JSONObject().put("ids", JSONArray(pending)).toString()
        val resp = ReportHttpClient.postForBody(context, endpoint(context, "seen"), body)
        if (resp != null && resp.first in 200..299) ReportTracker.markSeenSynced(context, pending)
    }

    private val FINAL = setOf("resolved", "wont_fix")
}

/** How a tracked report reads to the user (shared by Home, the list and notifications). */
object ReportNews {

    /** True when the fix ships in a newer version than the one installed. */
    fun isFixPending(r: ReportTracker.Record): Boolean {
        val fixed = r.fixedInVersion ?: return false
        return r.status == "resolved" && compareVersions(BuildConfig.VERSION_NAME, fixed) < 0
    }

    /**
     * The fixing version is live in the store, so "update" can be offered.
     * Before that (store review takes 1-2 days) the app says it's coming and
     * that we'll tell the user; the server bumps the news when it goes live.
     */
    fun canUpdate(r: ReportTracker.Record): Boolean = isFixPending(r) && r.fixAvailable == true

    fun title(context: Context, r: ReportTracker.Record): String = when {
        canUpdate(r)             -> context.getString(R.string.report_news_title_ready, r.fixedInVersion)
        isFixPending(r)          -> context.getString(R.string.report_news_title_coming, r.fixedInVersion)
        r.status == "resolved"   -> context.getString(R.string.report_news_title_fixed)
        r.status == "wont_fix"   -> context.getString(R.string.report_news_title_wont_fix)
        else                     -> context.getString(R.string.report_news_title_message)
    }

    fun compareVersions(a: String, b: String): Int {
        val pa = a.split(Regex("[^0-9]+")).filter { it.isNotEmpty() }.map { it.toIntOrNull() ?: 0 }
        val pb = b.split(Regex("[^0-9]+")).filter { it.isNotEmpty() }.map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = (pa.getOrElse(i) { 0 }) - (pb.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }
}

/**
 * System notifications for report news. Only used when the user allowed
 * notifications (asked once, right after sending a report); otherwise the
 * news only shows in the app (top-right bell).
 */
object ReportNotifier {

    /**
     * IMPORTANCE_HIGH so the news pops up as a banner. A channel's importance
     * can't be raised after creation, hence a new id; the first channel
     * ([OLD_CHANNEL_ID], IMPORTANCE_DEFAULT) only dropped into the shade and
     * went unnoticed on MIUI.
     */
    private const val CHANNEL_ID = "report_news"
    private const val OLD_CHANNEL_ID = "report_updates"
    const val EXTRA_OPEN_REPORT_NEWS = "tr.trafy.kamera.OPEN_REPORT_NEWS"

    /** Set by MainActivity when opened from a report notification; the nav graph opens "Geri bildirimlerim". */
    val openRequested = kotlinx.coroutines.flow.MutableStateFlow(false)

    fun canNotify(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** Posts one notification per record with news not yet announced. */
    fun notifyNews(context: Context, news: List<ReportTracker.Record>) {
        val fresh = news.filter { it.updatedAt > it.notifiedUpdatedAt }
        if (fresh.isEmpty() || !canNotify(context)) return
        ensureChannel(context)
        val open = Intent(context, MainActivity::class.java)
            .putExtra(EXTRA_OPEN_REPORT_NEWS, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(
            context, 7301, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val nm = NotificationManagerCompat.from(context)
        val logo = appLogo(context)
        for (r in fresh) {
            val body = r.message ?: r.title
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_report)
                .setLargeIcon(logo)
                .setContentTitle(ReportNews.title(context, r))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setWhen(System.currentTimeMillis())
                .build()
            val id = r.id.hashCode()
            try {
                // One notification per report. If an older one for the same report is
                // still in the shade, notify() would only update it in place, silently
                // and lower in the list; cancel first so the new answer arrives as new.
                nm.cancel(id)
                nm.notify(id, n)
            } catch (e: SecurityException) {
                return
            }
        }
        ReportTracker.markNotified(context, fresh.map { it.id })
    }

    /** The colour Trafy logo beside the text; the small icon can only be a white silhouette. */
    private fun appLogo(context: Context): Bitmap? = try {
        val px = context.resources.getDimensionPixelSize(android.R.dimen.notification_large_icon_width)
        ContextCompat.getDrawable(context, R.mipmap.ic_launcher)?.toBitmap(px, px)
    } catch (e: Exception) {
        null
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(OLD_CHANNEL_ID) != null) nm.deleteNotificationChannel(OLD_CHANNEL_ID)
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.report_notification_channel),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { description = context.getString(R.string.report_notification_channel_desc) }
        )
    }
}
