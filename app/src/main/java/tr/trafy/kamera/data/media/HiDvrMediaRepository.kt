package tr.trafy.kamera.data.media

import android.util.Log
import tr.trafy.kamera.data.model.MediaFile
import tr.trafy.kamera.data.network.DashcamHttpClient
import kotlinx.coroutines.delay

/**
 * Fetches, deletes and controls recording for HiSilicon (HiDVR) dashcam media files.
 *
 * Protocol flow (from RemoteFileManager.java + HiDvrProtocol.java):
 *  1. Stop recording — required before browsing
 *  2. GET getdirfilecount.cgi?&-dir=<sdPath> → var count="N"; — sets active directory server-side
 *  3. GET getfilelist.cgi?&-start=0&-end=N   → semicolon-separated file paths from active dir
 *  4. File HTTP URL = http://<ip><path>
 *  5. Thumbnail URL = same path but with .thm extension (HiDVR auto-generates .thm sidecars)
 *  6. Delete: deletefile.cgi?&-name=<path>   (path without "http://ip" prefix)
 *  7. Resume recording when done
 */
class HiDvrMediaRepository {

    companion object {
        private const val TAG = "Trafy.MediaRepo"
        private const val CGI = "/cgi-bin/hisnet"

        // HiDVR directory names — confirmed via getdircapability.cgi returning "emr,norm,photo"
        private const val DIR_NORMAL = "norm"
        private const val DIR_EVENT  = "emr"
        private const val DIR_PHOTO  = "photo"

        // Default dir set used when getdircapability.cgi is unavailable; matches the
        // single-camera HiSilicon firmware that has always worked here.
        private val FALLBACK_DIRS = listOf(DIR_NORMAL, DIR_EVENT, DIR_PHOTO)

        // Sentinel the HiDVR firmware sends instead of a listing while the cam
        // records, or after it dropped our registration. Recoverable:
        // register, pause recording and retry the listing once.
        private const val NOT_REGISTERED_TOKEN = "SvrFuncResult=\"-2222\""

        // How a cam that can't use its card answers `workmodecmd start`:
        // HTTP 200, `SvrFuncResult="sd is not ready"` then `"-1"` (report #47).
        private val CARD_NOT_READY = Regex("""sd\s*(is\s*)?not\s*ready""", RegexOption.IGNORE_CASE)

        /** True when a CGI body says the cam can't use its SD card right now. */
        fun isCardNotReady(body: String): Boolean = CARD_NOT_READY.containsMatchIn(body)
        // A register makes the cam (re)start recording ~0.5 s later; a stop
        // only sticks once that has happened (report #45).
        private const val REGISTER_SETTLE_MS = 1_000L

        // Tokens used to classify a directory name reported by getdircapability.cgi.
        // Source: HIDevUtil.getDoubleCameraBack*/In* in the reference golook app.
        private val BACK_TOKENS   = listOf("back_", "rear", "after")
        private val INSIDE_TOKENS = listOf("int_", "inside")
        private val EVENT_TOKENS  = listOf("emr", "lock", "event")
        private val NORMAL_TOKENS = listOf("norm")
        private val PHOTO_TOKENS  = listOf("photo")
    }

    /** Video/photo directories on the camera's SD card, grouped by camera channel. */
    private data class DirLayout(
        val front:  List<Pair<String, Boolean>>,  // (dir, isPhoto)
        val back:   List<Pair<String, Boolean>>,
        val inside: List<Pair<String, Boolean>>,
    ) {
        fun videoDirs():  List<Triple<String, String, Boolean>> = // (dir, hint, isPhoto=false)
            front .filter  { !it.second }.map { Triple(it.first, "Front",  false) } +
            back  .filter  { !it.second }.map { Triple(it.first, "Back",   false) } +
            inside.filter  { !it.second }.map { Triple(it.first, "Inside", false) }
        fun photoDirs(): List<Triple<String, String, Boolean>> =
            front .filter  {  it.second }.map { Triple(it.first, "Front",  true) } +
            back  .filter  {  it.second }.map { Triple(it.first, "Back",   true) } +
            inside.filter  {  it.second }.map { Triple(it.first, "Inside", true) }
    }

    // ── Recording control ──────────────────────────────────────────────────

    suspend fun stopRecording(deviceIp: String): Boolean {
        // Tell the recording watch this pause is deliberate, so a check that's
        // still polling doesn't report it as "the cam won't record".
        HiDvrRecordingWatch.notePaused()
        val ok = DashcamHttpClient.probe("http://$deviceIp$CGI/workmodecmd.cgi?&-cmd=stop")
        Log.d(TAG, "stopRecording → $ok")
        return ok
    }

    /** What the cam said to `workmodecmd start`. */
    enum class StartResult { ACCEPTED, CARD_NOT_READY, NO_ANSWER }

    /**
     * Asks the cam to record and reads its answer. A cam that can't use its
     * card answers HTTP 200 with `SvrFuncResult="sd is not ready"`, which used
     * to count as started: the Trafy Dos of report #47 refused every start
     * that way while the app said nothing. No side effects; see [startRecording].
     */
    suspend fun start(deviceIp: String): StartResult {
        val body = DashcamHttpClient.get("http://$deviceIp$CGI/workmodecmd.cgi?&-cmd=start")
        val result = when {
            body == null          -> StartResult.NO_ANSWER
            isCardNotReady(body)  -> StartResult.CARD_NOT_READY
            else                  -> StartResult.ACCEPTED
        }
        Log.d(TAG, "start → $result")
        return result
    }

    /**
     * Resume recording after Live, Media or a settings write. A refusal over
     * the card goes to [HiDvrRecordingWatch], so Home tells the user.
     */
    suspend fun startRecording(deviceIp: String): Boolean {
        val result = start(deviceIp)
        if (result == StartResult.CARD_NOT_READY) HiDvrRecordingWatch.noteCardNotReady()
        return result == StartResult.ACCEPTED
    }

    /**
     * Whether the cam is writing clips right now: `running` from
     * `getworkstate.cgi` (`var workmode="NORM_REC"; var running="true";
     * var emrrecord="false";`). GoLook's preview polls the same field and
     * starts recording when it reads false. Null when the cam doesn't answer
     * or omits the field, so callers can't mistake "unknown" for "stopped".
     */
    suspend fun isRecording(deviceIp: String, clientIp: String): Boolean? {
        val url = "http://$deviceIp$CGI/getworkstate.cgi?"
        var body = DashcamHttpClient.get(url)
        if (body?.contains(NOT_REGISTERED_TOKEN) == true) {
            registerClient(deviceIp, clientIp)
            body = DashcamHttpClient.get(url)
        }
        if (body == null) return null
        Log.i(TAG, "workstate: ${body.replace('\n', ' ').trim().take(160)}")
        return when (parseVarString(body, "running")?.trim()?.lowercase()) {
            "true", "1"  -> true
            "false", "0" -> false
            else         -> null
        }
    }

    /** SD card state as `getsdstatus.cgi` reports it. */
    enum class SdCardState { OK, MISSING, ERROR }

    data class SdCardStatus(val state: SdCardState, val totalMb: Long?, val freeMb: Long?)

    /**
     * SD card status from `getsdstatus.cgi`. The `sdstatus` values follow
     * GoLook's HiDvrProtocol.getSdState: "1" = mounted, "0" = no card, and
     * anything else (e.g. "4") = a card the cam can't use. Space comes back as
     * "N MB" or a bare "N". Null when the cam doesn't answer or the firmware
     * lacks the CGI.
     */
    suspend fun sdCardStatus(deviceIp: String): SdCardStatus? {
        val body = DashcamHttpClient.get("http://$deviceIp$CGI/getsdstatus.cgi?") ?: return null
        Log.i(TAG, "sdstatus: ${body.replace('\n', ' ').trim().take(160)}")
        val state = when (parseVarString(body, "sdstatus")?.trim() ?: return null) {
            "1"  -> SdCardState.OK
            "0"  -> SdCardState.MISSING
            else -> SdCardState.ERROR
        }
        return SdCardStatus(state, parseMb(body, "sdtotalspace"), parseMb(body, "sdfreespace"))
    }

    private fun parseMb(body: String, key: String): Long? =
        parseVarString(body, key)?.replace("MB", "", ignoreCase = true)?.trim()?.toLongOrNull()

    suspend fun registerClient(deviceIp: String, clientIp: String): Boolean {
        val ok = DashcamHttpClient.probe(
            "http://$deviceIp$CGI/client.cgi?&-operation=register&-ip=$clientIp"
        )
        Log.d(TAG, "registerClient → $ok")
        return ok
    }

    // ── Multi-camera live switching ───────────────────────────────────────

    /**
     * Camera channel keys this device exposes, always ordered Front → Back → Inside.
     * Reuses the same `getdircapability.cgi` probe that media browsing uses: a device
     * with `back_*` / `rear*` / `after*` directories has a rear camera wired up, and
     * `int_*` / `inside*` directories indicate an inside camera. Returns at least
     * `["Front"]` since every HiDVR unit has a primary lens.
     */
    suspend fun discoverCameras(deviceIp: String): List<String> {
        val layout = discoverDirs(deviceIp)
        return buildList {
            add("Front")
            if (layout.back.isNotEmpty())   add("Back")
            if (layout.inside.isNotEmpty()) add("Inside")
        }
    }

    /**
     * Tells the camera to route the given channel onto /livestream/1.
     * camid: 0=Front, 1=Back, 2=Inside (matches the reference golook app's convention).
     * Callers must restart their RTSP player after this returns — the stream URL
     * stays the same but its contents change to the selected lens.
     */
    suspend fun selectLiveCamera(deviceIp: String, camid: Int): Boolean {
        val url = "http://$deviceIp$CGI/getcamchnl.cgi?&-camid=$camid"
        val body = DashcamHttpClient.get(url)
        Log.i(TAG, "selectLiveCamera: camid=$camid body=${body?.take(80)}")
        return body != null
    }

    suspend fun unregisterClient(deviceIp: String, clientIp: String) {
        DashcamHttpClient.probe(
            "http://$deviceIp$CGI/client.cgi?&-operation=unregister&-ip=$clientIp"
        )
        Log.d(TAG, "unregisterClient sent")
        delay(1_000)
    }

    // ── File listing ───────────────────────────────────────────────────────

    /**
     * Fetches all video files (normal + event directories, all camera channels)
     * sorted newest-first. For dual-camera HiSilicon firmware, discovers rear/inside
     * channel directories via getdircapability.cgi; single-camera firmware keeps
     * the long-standing norm+emr behavior.
     */
    suspend fun fetchVideos(deviceIp: String, clientIp: String): List<MediaFile> {
        prepareSession(deviceIp, clientIp)
        val layout = discoverDirs(deviceIp)
        val perDir = layout.videoDirs().map { (dir, hint, isPhoto) ->
            fetchDir(deviceIp, clientIp, dir, isPhoto, cameraHint = hint)
        }
        // Report #18: when NO video dir answered (cam rebooting, still in
        // RECORD mode, registration lost) we used to return an empty list and
        // the UI said "Henüz video kaydedilmedi" for a card full of footage.
        // Fail instead so the screen offers a retry. One dir failing while
        // another answers is still a valid (partial) listing — fallback dirs
        // that don't exist on single-cam firmware fail that way too.
        if (perDir.isNotEmpty() && perDir.all { it == null }) {
            throw java.io.IOException("No video directory answered the file-list request")
        }
        val files = perDir.filterNotNull().flatten()
        // A dir that failed while the others came back empty means we don't
        // know the card is empty. Right after a format the Uno Pro counted 1
        // clip in norm but rejected the listing (-2222). Say "retry", not
        // "Henüz video kaydedilmedi", which reads as "the cam isn't recording".
        if (files.isEmpty() && perDir.any { it == null }) {
            throw java.io.IOException("A video directory failed to list and the rest were empty")
        }
        return files.sortedByDescending { it.name }
    }

    /**
     * Fetches all photo files across every camera channel sorted newest-first.
     */
    suspend fun fetchPhotos(deviceIp: String, clientIp: String): List<MediaFile> {
        prepareSession(deviceIp, clientIp)
        val layout = discoverDirs(deviceIp)
        // Photos stay lenient: a failed photo listing mustn't hide the videos.
        val all = layout.photoDirs().flatMap { (dir, hint, isPhoto) ->
            fetchDir(deviceIp, clientIp, dir, isPhoto, cameraHint = hint).orEmpty()
        }
        return all.sortedByDescending { it.name }
    }

    /**
     * Prepares the cam for a listing pass. Called at the head of each fetch*
     * because Live's `onLeave` can race in mid-load and flip the cam back to
     * RECORD.
     */
    private suspend fun prepareSession(deviceIp: String, clientIp: String) {
        pauseRecording(deviceIp, clientIp)
    }

    /**
     * Registers us and pauses recording, which listings need: while the cam
     * records it answers every count / list with `SvrFuncResult="-2222"`.
     *
     * Report #45 (iOS, videos missing, photos fine): we used to stop, then
     * register, and do it again for every fetch. On this firmware a register
     * makes the cam (re)start recording ~0.5 s later, and a stop sent before
     * then doesn't stick, so listings raced a restart. Measured on the office
     * Uno Pro 2026-12-15: register, wait, then stop, and the cam stays paused.
     * A cam that is already paused is left alone; registering it would start
     * it again. If the cam doesn't say, register, wait and stop anyway.
     */
    suspend fun pauseRecording(deviceIp: String, clientIp: String) {
        if (isRecording(deviceIp, clientIp) == false) return
        registerClient(deviceIp, clientIp)
        delay(REGISTER_SETTLE_MS)
        stopRecording(deviceIp)
    }

    /**
     * After a `-2222`: the cam is recording again or dropped us. Register,
     * let the restart that triggers happen, then stop (see [pauseRecording]).
     */
    private suspend fun reRegisterAndPause(deviceIp: String, clientIp: String) {
        registerClient(deviceIp, clientIp)
        delay(REGISTER_SETTLE_MS)
        stopRecording(deviceIp)
    }

    // ── Delete ─────────────────────────────────────────────────────────────

    /**
     * Deletes a single file on the dashcam.
     * The camera expects the SD-card path without the "http://ip" prefix.
     */
    suspend fun deleteFile(deviceIp: String, file: MediaFile): Boolean {
        val url = "http://$deviceIp$CGI/deletefile.cgi?&-name=${file.path}"
        val ok  = DashcamHttpClient.probe(url)
        Log.i(TAG, "delete ${file.name} → $ok")
        return ok
    }

    // ── Private helpers ────────────────────────────────────────────────────

    /**
     * Probes getdircapability.cgi? and classifies each reported dir into
     * (front/back/inside) × (video/photo) buckets. Falls back to the static
     * norm+emr+photo set when the probe fails or returns nothing usable,
     * preserving behavior for every single-camera HiDVR already in the field.
     */
    private suspend fun discoverDirs(deviceIp: String): DirLayout {
        val body = DashcamHttpClient.get("http://$deviceIp$CGI/getdircapability.cgi?")
        val capability = body?.let { parseVarString(it, "capability") }
        val dirs = capability
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .takeUnless { it.isNullOrEmpty() }
            ?: FALLBACK_DIRS
        Log.i(TAG, "discoverDirs: $dirs")

        val front  = mutableListOf<Pair<String, Boolean>>()
        val back   = mutableListOf<Pair<String, Boolean>>()
        val inside = mutableListOf<Pair<String, Boolean>>()
        for (dir in dirs) {
            val lower = dir.lowercase()
            val bucket = when {
                BACK_TOKENS.any   { lower.contains(it) } -> back
                INSIDE_TOKENS.any { lower.contains(it) } -> inside
                else                                     -> front
            }
            val isPhoto = when {
                PHOTO_TOKENS.any { lower.contains(it) }  -> true
                NORMAL_TOKENS.any { lower.contains(it) } -> false
                EVENT_TOKENS.any { lower.contains(it) }  -> false
                else -> continue  // unknown dir kind, skip so we don't mis-route
            }
            bucket.add(dir to isPhoto)
        }
        return DirLayout(front, back, inside)
    }

    /**
     * Fetches all files in one SD-card directory.
     * Two-step: first getdirfilecount (sets the active directory server-side), then getfilelist.
     *
     * @return the files (empty when the dir genuinely has none), or null when
     *   the cam didn't answer — callers must not show that as "no videos".
     */
    private suspend fun fetchDir(
        deviceIp: String,
        clientIp: String,
        sdDir: String,
        isPhoto: Boolean,
        cameraHint: String? = null,
    ): List<MediaFile>? {
        val base = "http://$deviceIp$CGI"

        // Step 1: get count AND tell the camera which directory we want.
        // While the cam records, or after it dropped our registration, it
        // answers every listing request with `SvrFuncResult="-2222"`. Detect
        // that sentinel, register + pause, and retry once.
        var countBody = DashcamHttpClient.get("$base/getdirfilecount.cgi?&-dir=$sdDir")
        if (countBody?.contains(NOT_REGISTERED_TOKEN) == true) {
            Log.w(TAG, "fetchDir($sdDir): count rejected (-2222) — registering, pausing and retrying")
            reRegisterAndPause(deviceIp, clientIp)
            countBody = DashcamHttpClient.get("$base/getdirfilecount.cgi?&-dir=$sdDir")
        }
        if (countBody == null) {
            Log.w(TAG, "getdirfilecount failed for $sdDir")
            return null
        }
        if (countBody.contains(NOT_REGISTERED_TOKEN)) {
            Log.w(TAG, "fetchDir($sdDir): still not-registered after retry — giving up")
            return null
        }
        val count = parseVarInt(countBody, "count")
        Log.d(TAG, "dir=$sdDir count=$count hint=$cameraHint")
        if (count <= 0) return emptyList()

        // Step 2: list files — getdirfilelist.cgi uses -dir + 0-based inclusive end index
        val listUrl = "$base/getdirfilelist.cgi?&-dir=$sdDir&-start=0&-end=${count - 1}"
        var listBody = DashcamHttpClient.get(listUrl)
        // The G3518 firmware sometimes returns 200 with an empty body under
        // stress (e.g. shortly after several parallel range requests). It's a
        // transient cam-side hiccup — retry once with a small backoff before
        // giving up. Without this, the user sees "0 videos" for a cam that
        // clearly has files (count > 0).
        if (listBody.isNullOrBlank() && count > 0) {
            Log.w(TAG, "getfilelist returned empty body for $sdDir despite count=$count — retrying after 600ms")
            kotlinx.coroutines.delay(600)
            listBody = DashcamHttpClient.get(listUrl)
        }
        // The cam can also reject the listing itself with -2222 while the count
        // went through: it started recording in between (report #45). Register,
        // pause and retry once.
        if (listBody?.contains(NOT_REGISTERED_TOKEN) == true) {
            Log.w(TAG, "getdirfilelist($sdDir) rejected (-2222) despite count=$count — registering, pausing and retrying")
            reRegisterAndPause(deviceIp, clientIp)
            listBody = DashcamHttpClient.get(listUrl)
        }
        if (listBody == null) {
            Log.w(TAG, "getfilelist failed for $sdDir")
            return null
        }
        if (listBody.contains(NOT_REGISTERED_TOKEN)) {
            Log.w(TAG, "getdirfilelist($sdDir) still rejected after retry — giving up")
            return null
        }
        if (listBody.isBlank() && count > 0) {
            // Surface as an error to the caller so the UI shows "retry" instead
            // of pretending the SD card is empty.
            throw RuntimeException("Camera returned an empty file list for $sdDir despite reporting $count files. Probably overloaded — try again in a few seconds.")
        }

        val paths = parseSemicolonList(listBody).filter { path -> isMediaFile(path) }
        if (paths.isEmpty()) {
            // count > 0 but nothing we can show: a failure, not an empty dir
            // (fetchVideos turns it into "retry" unless another dir listed).
            // Log what the cam sent so a report shows it.
            Log.e(TAG, "getdirfilelist($sdDir): no media paths despite count=$count; body=${logSnippet(listBody)}")
            return null
        }

        return paths
            .map { path ->
                // Camera returns paths like "sd//norm/file.MP4" — prepend "/" for HTTP
                val httpUrl      = "http://$deviceIp/$path"
                // Trafy Uno Pro / G3518 firmware doesn't generate `.thm`
                // sidecars (probed → 404). Route video thumbnails through
                // the client-side frame-extraction fetcher; photos use their
                // own URL since they ARE images.
                val thumbnailUrl = if (isPhoto) httpUrl
                                   else HiDvrThumbnailFetcher.urlFor(deviceIp, path)
                MediaFile(
                    path         = path,
                    httpUrl      = httpUrl,
                    thumbnailUrl = thumbnailUrl,
                    name         = path.substringAfterLast('/'),
                    isPhoto      = isPhoto,
                    cameraHint   = cameraHint,
                )
            }
    }

    /** Parses `var key="value";` and returns the value, or null if not found. */
    private fun parseVarString(body: String, key: String): String? {
        val marker   = "var $key=\""
        val start    = body.indexOf(marker).takeIf { it >= 0 } ?: return null
        val valStart = start + marker.length
        val end      = body.indexOf('"', valStart).takeIf { it >= 0 } ?: return null
        return body.substring(valStart, end)
    }

    /** Parses "var count=\"5\";" and returns 5. */
    private fun parseVarInt(body: String, key: String): Int {
        val marker   = "var $key=\""
        val start    = body.indexOf(marker).takeIf { it >= 0 } ?: return 0
        val valStart = start + marker.length
        val end      = body.indexOf('"', valStart).takeIf { it >= 0 } ?: return 0
        return body.substring(valStart, end).trim().toIntOrNull() ?: 0
    }

    /** Splits a semicolon-delimited list and returns non-empty trimmed entries. */
    private fun parseSemicolonList(body: String): List<String> =
        body.split(';').map { it.trim() }.filter { it.isNotEmpty() }

    /** True if the path extension looks like a video or photo (not a .thm / .TXT sidecar). */
    private fun isMediaFile(path: String): Boolean {
        val ext = path.substringAfterLast('.').lowercase()
        return ext in setOf("mp4", "h264", "mov", "avi", "jpg", "jpeg")
    }

    /** The start of a CGI body on one line, for the log. */
    private fun logSnippet(body: String?): String {
        val flat = body?.lines()?.joinToString(" ")?.trim().orEmpty()
        return if (flat.isEmpty()) "<empty>" else flat.take(240)
    }
}
