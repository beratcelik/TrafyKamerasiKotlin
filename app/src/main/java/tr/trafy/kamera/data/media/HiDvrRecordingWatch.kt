package tr.trafy.kamera.data.media

import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

/** Why a HiSilicon cam isn't recording, as Home explains it to the user. */
enum class RecordingIssue { NO_SD_CARD, SD_CARD_ERROR, NOT_RECORDING }

/**
 * Checks that a HiSilicon (HiDVR) cam is actually recording.
 *
 * Report #39 (Trafy Dos: "doesn't record, SD card inserted, live view works,
 * formatted, factory reset"): the app never looked at whether the cam was
 * recording. Live, Media and Settings pause it (`workmodecmd stop`) and resume
 * on exit, so a cam left stopped looked the same as a working one until the
 * user went looking for clips. So did a cam that can't use its card.
 *
 * [check] runs when the user lands on Home. It reads `getworkstate.cgi`. If
 * the cam is idle it sends `workmodecmd start`, as GoLook's preview does, and
 * reads the state again. If the cam still isn't recording, [issue] holds the
 * reason (from `getsdstatus.cgi`) and Home tells the user what to do.
 *
 * Report #47 (Trafy Dos, a dead card): the cam answered every `start` with
 * `sd is not ready`, but the work state can still say running="true" (as it
 * does with no card at all), so the watch saw nothing. Any `start` refused
 * that way now raises [RecordingIssue.SD_CARD_ERROR] ([noteCardNotReady]),
 * and [check] asks the cam to start whenever its card is in doubt.
 */
object HiDvrRecordingWatch {

    private const val TAG = "Trafy.RecWatch"
    private const val VERIFY_INTERVAL_MS = 1_500L
    const val VERIFY_ATTEMPTS_DEFAULT = 4
    /** A freshly formatted card needs a few more seconds before the first clip opens. */
    const val VERIFY_ATTEMPTS_AFTER_FORMAT = 8

    private val _issue = MutableStateFlow<RecordingIssue?>(null)
    val issue: StateFlow<RecordingIssue?> = _issue.asStateFlow()

    private val mutex = Mutex()

    /**
     * Bumped every time the app pauses recording on purpose (entering Live,
     * Media, a settings write, a format). A check that sees it change gives up
     * instead of reporting the deliberate pause as a fault.
     */
    private val pauses = AtomicInteger(0)

    fun notePaused() { pauses.incrementAndGet() }

    fun clear() { _issue.value = null }

    /**
     * The cam refused `workmodecmd start` with "sd is not ready": it can't
     * record to its card. A missing card keeps its own, more specific notice.
     */
    fun noteCardNotReady() {
        if (_issue.value == RecordingIssue.NO_SD_CARD) return
        Log.w(TAG, "cam refused to record: SD card not ready")
        _issue.value = RecordingIssue.SD_CARD_ERROR
    }

    suspend fun check(
        deviceIp: String,
        clientIp: String,
        verifyAttempts: Int = VERIFY_ATTEMPTS_DEFAULT,
    ) {
        mutex.withLock {
            val pausesAtStart = pauses.get()
            val found = evaluate(deviceIp, clientIp, verifyAttempts) { pauses.get() != pausesAtStart }
            if (pauses.get() != pausesAtStart) {
                // The app paused the cam on purpose while we were looking. Keep
                // whatever Home already shows; the next Home visit checks again.
                Log.i(TAG, "check($deviceIp): recording paused by the app mid-check, result dropped")
            } else {
                Log.i(TAG, "check($deviceIp) → ${found ?: "recording"}")
                _issue.value = found
            }
        }
    }

    private suspend fun evaluate(
        ip: String,
        clientIp: String,
        verifyAttempts: Int,
        interrupted: () -> Boolean,
    ): RecordingIssue? {
        val repo = HiDvrMediaRepository()
        // Card first: with its card pulled, the Trafy Dos (HiCV610 fw
        // 1.0.1.3) still answers running="true", so the work state alone
        // would hide a missing card. The Uno Pro (G3518) answers false.
        val sd = repo.sdCardStatus(ip)
        if (sd?.state == HiDvrMediaRepository.SdCardState.MISSING) return RecordingIssue.NO_SD_CARD
        val running = repo.isRecording(ip, clientIp)
        // Firmware without getworkstate: say nothing rather than guess, and
        // don't send `start` to a cam that may already be recording.
        if (running == null) return null
        if (running == true) {
            // The Dos reports running="true" even when it can't write to its
            // card. Only ask when the card is in doubt (an odd sdstatus, or a
            // `start` it already refused): a recording cam accepts `start`,
            // one with an unusable card says "sd is not ready" (report #47).
            val inDoubt = sd?.state == HiDvrMediaRepository.SdCardState.ERROR ||
                _issue.value == RecordingIssue.SD_CARD_ERROR
            if (!inDoubt) return null
            Log.i(TAG, "cam says it records but its card is in doubt (sd=${sd?.state}) — asking it to start")
            repeat(verifyAttempts) { attempt ->
                if (interrupted()) return null
                if (repo.start(ip) != HiDvrMediaRepository.StartResult.CARD_NOT_READY) return null
                if (attempt < verifyAttempts - 1) delay(VERIFY_INTERVAL_MS)
            }
            return RecordingIssue.SD_CARD_ERROR
        }
        if (interrupted()) return null

        Log.i(TAG, "cam is not recording (sd=${sd?.state}, ${sd?.freeMb}/${sd?.totalMb} MB free) — starting it")
        var lastStart = repo.start(ip)
        repeat(verifyAttempts) {
            delay(VERIFY_INTERVAL_MS)
            if (interrupted()) return null
            if (repo.isRecording(ip, clientIp) == true) {
                Log.i(TAG, "cam recording again after start")
                return null
            }
            // A card still mounting after a format refuses the first start:
            // ask again rather than wait on a start the cam threw away.
            if (lastStart == HiDvrMediaRepository.StartResult.CARD_NOT_READY) lastStart = repo.start(ip)
        }
        return if (sd?.state == HiDvrMediaRepository.SdCardState.ERROR ||
            lastStart == HiDvrMediaRepository.StartResult.CARD_NOT_READY
        ) {
            RecordingIssue.SD_CARD_ERROR
        } else {
            RecordingIssue.NOT_RECORDING
        }
    }
}
