package tr.trafy.kamera.data.report

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Once a day, asks the server about tracked reports and posts a system
 * notification for news the user hasn't seen. Scheduled only while there is
 * something to track; the app-side check on resume covers the rest.
 */
class ReportStatusWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val news = ReportStatusService.refresh(applicationContext, force = true)
        ReportNotifier.notifyNews(applicationContext, news)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "report-status-daily"

        /** Debug builds only: run the daily check once, [delaySeconds] from now (to test notifications). */
        fun runOnceForDebug(context: Context, delaySeconds: Long = 10) {
            WorkManager.getInstance(context.applicationContext).enqueue(
                OneTimeWorkRequestBuilder<ReportStatusWorker>().setInitialDelay(delaySeconds, TimeUnit.SECONDS).build()
            )
        }

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<ReportStatusWorker>(24, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
