package tr.trafy.kamera

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import tr.trafy.kamera.data.report.ReportNotifier
import tr.trafy.kamera.data.sensors.GpsLogger
import tr.trafy.kamera.ui.navigation.AppNavigation
import tr.trafy.kamera.ui.theme.TrafyKamerasiKotlinTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleReportNotification(intent)
        setContent {
            TrafyKamerasiKotlinTheme {
                AppNavigation()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleReportNotification(intent)
    }

    /** Tapped a "your report was fixed" notification: open "Geri bildirimlerim". */
    private fun handleReportNotification(intent: Intent?) {
        if (intent?.getBooleanExtra(ReportNotifier.EXTRA_OPEN_REPORT_NEWS, false) == true) {
            intent.removeExtra(ReportNotifier.EXTRA_OPEN_REPORT_NEWS)
            ReportNotifier.openRequested.value = true
        }
    }

    override fun onResume() {
        super.onResume()
        // Phase 1: foreground-only GPS logging. Idempotent — no-op if the
        // user hasn't opted in or the phone isn't on a dashcam Wi-Fi.
        GpsLogger.startIfEnabled(applicationContext)
    }

    override fun onPause() {
        // Releasing the GPS listener saves battery the moment the user
        // backgrounds the app or switches to another activity. Phase 2
        // (a foreground service) is what would survive this.
        GpsLogger.stop()
        super.onPause()
    }
}
