package tr.trafy.kamera.ui.viewmodel

import android.app.Application
import android.media.MediaScannerConnection
import android.os.Environment
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import tr.trafy.kamera.data.allwinner.AllwinnerRtp2pClient
import tr.trafy.kamera.data.media.AllwinnerMediaRepository
import tr.trafy.kamera.data.media.AllwinnerSdInfo
import tr.trafy.kamera.data.media.CamHttpGate
import tr.trafy.kamera.data.media.EeasytechMediaRepository
import tr.trafy.kamera.data.media.GeneralplusMediaRepository
import tr.trafy.kamera.data.media.GeneralplusSpeakerMute
import tr.trafy.kamera.data.media.HiDvrMediaRepository
import tr.trafy.kamera.data.media.RecordingIssue
import tr.trafy.kamera.data.media.HiDvrRecordingWatch
import tr.trafy.kamera.data.model.ChipsetProtocol
import tr.trafy.kamera.data.model.DeviceInfo
import tr.trafy.kamera.data.model.MediaFile
import tr.trafy.kamera.data.network.DashcamHttpClient
import tr.trafy.kamera.data.settings.AiOverlayPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Live progress snapshot for a single file download. */
data class DownloadState(
    val pct          : Int,    // 0–100
    val receivedMb   : Float,
    val totalMb      : Float,
    val speedMbPerSec: Float,
)

sealed class MediaUiState {
    object NotConnected : MediaUiState()
    object Loading      : MediaUiState()
    data class Loaded(
        val videos: List<MediaFile>,
        val photos: List<MediaFile>,
        // Non-null only for chipsets that report SD-card capacity (Allwinner).
        val sdInfo: AllwinnerSdInfo? = null,
        // Trafy Uno: true while the list is being re-read from the cam in the
        // background (idle re-entry, app back to foreground, tab revisit,
        // after a delete). The old list stays on screen — dropping it for a
        // spinner on the user's first touch read as the app freezing (report
        // #43). Other chipsets still reload behind a spinner: their thumbnails
        // are cam URLs queued on CamHttpGate, which a reload invalidates.
        val refreshing: Boolean = false,
    ) : MediaUiState()
    data object Error : MediaUiState()
    /** Trafy Uno only: the cam reports no readable recording (empty or faulty SD card). */
    data object NoReadableFiles : MediaUiState()
    /** HiSilicon: the listing failed and the cam refused to record, "sd is not ready" (report #47). */
    data object CardNotReady : MediaUiState()
}

/** Transient user-facing message kinds. Resolved to localized strings in MediaScreen. */
sealed class MediaUserMessage {
    data object PlaybackFailed : MediaUserMessage()
    data object DownloadFailed : MediaUserMessage()
    data object BusyPlayback   : MediaUserMessage()
    /** The tapped recording is no longer on the card (looped over since the list was read). */
    data object FileGone       : MediaUserMessage()
    data class  DownloadComplete(val filename: String) : MediaUserMessage()
}

class MediaViewModel(app: Application) : AndroidViewModel(app) {

    private companion object {
        const val TAG = "Trafy.MediaVM"

        // Emit the Allwinner playback URI once we have ~512 KB or 2 s of buffered data.
        const val BUFFERED_EMIT_BYTES     = 512L * 1024L
        const val BUFFERED_EMIT_DELAY_MS  = 2_000L
        const val EOF_IDLE_MS             = 15_000L
        // If the device doesn't send a single UDP packet within this window, give up —
        // the firmware is refusing to stream (same behaviour the OEM app hits).
        const val INITIAL_RX_TIMEOUT_MS   = 6_000L
        // GeneralPlus / HiDVR firmwares pause SD recording while in PLAYBACK
        // mode (browse/download). When the user is idle on the Media tab we
        // auto-exit playback so the cam can keep recording; the next user
        // interaction re-enters playback and refreshes the file list.
        const val IDLE_PLAYBACK_TIMEOUT_MS = 30_000L
    }

    private val hiDvrRepo     = HiDvrMediaRepository()
    private val eeasyRepo     = EeasytechMediaRepository()
    private val gpRepo        = GeneralplusMediaRepository(GeneralplusSpeakerMute(app))
    private val allwinnerRepo = AllwinnerMediaRepository()
    private val mstarRepo     = tr.trafy.kamera.data.media.MstarMediaRepository()

    /**
     * Application-scoped supervisor for cam-side cleanup calls (exit
     * playback / settings, re-arm rec=1). Survives activity death so the
     * cam doesn't stay stuck on "continue in app" when the user kills
     * the app from the Media tab. See [onLeave].
     */
    private val cleanupScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )

    private val _uiState = MutableStateFlow<MediaUiState>(MediaUiState.NotConnected)
    val uiState: StateFlow<MediaUiState> = _uiState

    // Currently downloading file names (to show progress in UI)
    private val _downloading = MutableStateFlow<Set<String>>(emptySet())
    val downloading: StateFlow<Set<String>> = _downloading

    // The AI overlay toggle is a single user preference shared across every
    // screen that has one (Live, GP/HiDVR/Allwinner playback, Media browsing
    // burn-in). The shared flow is in AiOverlayPreferences and is backed by
    // SharedPreferences, so the choice persists across app restarts.
    val aiOverlayEnabled: StateFlow<Boolean> = AiOverlayPreferences.state(app)

    fun toggleAiOverlay() { AiOverlayPreferences.set(getApplication(), !aiOverlayEnabled.value) }
    fun setAiOverlay(on: Boolean) { AiOverlayPreferences.set(getApplication(), on) }

    // Live DownloadState per file name; only present while a GP download is active.
    private val _downloadProgress = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val downloadProgress: StateFlow<Map<String, DownloadState>> = _downloadProgress

    // Stores running download jobs so they can be cancelled by file name.
    private val downloadJobs  = mutableMapOf<String, Job>()
    // Last (bytes, timeMs) sample per file for rolling speed calculation.
    private val speedSamples  = mutableMapOf<String, Pair<Long, Long>>()

    /**
     * Emits the RTSP URL once a GeneralPlus file is ready to play.
     * MediaScreen observes this and opens the URL in the system video player.
     * Reset to null after consumption.
     */
    private val _playbackUri = MutableStateFlow<String?>(null)
    val playbackUri: StateFlow<String?> = _playbackUri

    /** True while the camera is being prepared for file playback (loading spinner). */
    private val _isPreparingPlayback = MutableStateFlow(false)
    val isPreparingPlayback: StateFlow<Boolean> = _isPreparingPlayback

    /**
     * Emits the temp-file URI for Allwinner RTP2P playback once enough data has
     * been buffered to start decoding. Cleared when playback ends.
     */
    private val _allwinnerPlaybackUri = MutableStateFlow<String?>(null)
    val allwinnerPlaybackUri: StateFlow<String?> = _allwinnerPlaybackUri

    /** Transient user-facing message kinds; MediaScreen resolves each to a localized string. */
    private val _userMessages = MutableSharedFlow<MediaUserMessage>(extraBufferCapacity = 4)
    val userMessages: SharedFlow<MediaUserMessage> = _userMessages.asSharedFlow()

    // Allwinner playback stream lifecycle — at most one active at a time since the
    // device's RTP2P channel is single-stream (see PCAP; all observed playback was
    // serialised). Download uses the same channel, so we reject one while the other
    // is active.
    private var allwinnerStreamJob: Job? = null
    @Volatile private var allwinnerStreamActive: Boolean = false

    private var loadedDevice: DeviceInfo? = null
    private var loadJob: Job?             = null
    /** Device whose list the current [MediaUiState.Loaded] shows; lets [load] refresh it in place. */
    private var listedDevice: DeviceInfo? = null

    /** Idle-exit watchdog. Active while we're in PLAYBACK mode on the Media tab. */
    private var idleJob: Job? = null
    /** True when the watchdog has put the cam back in RECORD mode; next interaction re-enters PLAYBACK. */
    @Volatile private var idleExited: Boolean = false
    /** True when the screen put the cam back in RECORD mode because the app went to background. */
    @Volatile private var pausedForBackground: Boolean = false

    // ── Public API ─────────────────────────────────────────────────────────

    fun load(device: DeviceInfo) {
        val ip = device.protocol.deviceIp
        if (loadedDevice == device && _uiState.value is MediaUiState.Loaded) {
            Log.d(TAG, "load: already loaded for $ip, re-entering playback only")
            viewModelScope.launch { enterPlayback(device) }
            return
        }
        loadedDevice = device
        loadJob?.cancel()
        // Cancel any pending idle-exit timer from a previous successful
        // load. Otherwise that 30s timer fires mid-load, calls
        // leavePlayback (= startRecording for HiDvr), flips the cam back
        // to RECORD, and every subsequent `getdirfilecount` returns
        // SvrFuncResult="-2222" because the cam refuses listing requests
        // while recording.
        idleJob?.cancel()
        idleJob = null
        idleExited = false
        // Invalidate any stale Coil thumbnail extractions queued behind
        // CamHttpGate — they would otherwise tie up the gate (each MMR can
        // hang for the kernel TCP timeout, ~minutes) and starve this fresh
        // listing pass. New thumbnail requests for the new file list run
        // under the bumped generation and proceed normally.
        CamHttpGate.bumpGeneration()
        // Trafy Uno: refresh in place when this device's list is already on screen.
        val shown = (_uiState.value as? MediaUiState.Loaded)?.takeIf {
            device.protocol == ChipsetProtocol.GENERALPLUS && listedDevice == device
        }
        loadJob = viewModelScope.launch {
            Log.i(TAG, "load: fetching for $ip${if (shown != null) " (refreshing in place)" else ""}")
            _uiState.value = shown?.copy(refreshing = true) ?: MediaUiState.Loading
            try {
                val (videos, photos) = if (device.protocol == ChipsetProtocol.GENERALPLUS) {
                    // GeneralPlus: one session lists videos and photos, hands the
                    // list over, then fetches the missing thumbnails. This job
                    // stays active through the thumbnail phase; the list is
                    // already on screen by then.
                    val thumbDir = File(getApplication<Application>().cacheDir, "gp_thumbs")
                    var published = false
                    val r = gpRepo.fetchFiles(
                        thumbDir, device.protocol.deviceIp,
                        onListed = { files ->
                            withContext(Dispatchers.Main) {
                                showLoaded(device, files.videos, files.photos, null)
                            }
                            published = true
                        },
                        onThumb = ::applyGpThumb,
                    )
                    // The session swallows cancellation; don't report a load
                    // that was superseded or left as an error.
                    ensureActive()
                    when (r) {
                        is GeneralplusMediaRepository.GpFetchResult.Files -> {
                            if (published) return@launch
                            Pair(r.videos, r.photos)   // empty card: returned before onListed
                        }
                        GeneralplusMediaRepository.GpFetchResult.NoReadableFiles -> {
                            listedDevice = null
                            _uiState.value = MediaUiState.NoReadableFiles
                            resumeRecordingAfterFailedLoad(device)
                            return@launch
                        }
                        null -> throw Exception("Could not load media files")
                    }
                } else {
                    enterPlayback(device)
                    Pair(fetchVideos(device), fetchPhotos(device))
                }
                val sdInfo = if (device.protocol == ChipsetProtocol.ALLWINNER_V853) {
                    allwinnerRepo.fetchSdInfo(device.protocol.deviceIp)
                } else null
                showLoaded(device, videos, photos, sdInfo)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "load failed: ${e.message}")
                listedDevice = null
                _uiState.value = MediaUiState.Error
                resumeRecordingAfterFailedLoad(device)
                // A cam that can't use its card fails every listing; say so
                // instead of a bare "couldn't load" (report #47).
                if (device.protocol == ChipsetProtocol.HI_DVR &&
                    HiDvrRecordingWatch.issue.value == RecordingIssue.SD_CARD_ERROR
                ) {
                    _uiState.value = MediaUiState.CardNotReady
                }
            }
        }
    }

    /**
     * Listing put the cam in PLAYBACK mode (GP SetMode, HiDvr stopRecording,
     * Easytech enterPlayback), which stops recording. The idle watchdog only
     * restores RECORD from the Loaded state, so after a failed listing the cam
     * stayed stopped for as long as the user sat on the Media tab — and every
     * "Retry" stopped it again, so a freshly formatted Uno never closed its
     * first clip (report #37). Hand the cam back to recording right away;
     * Retry re-enters PLAYBACK through [load].
     */
    private suspend fun resumeRecordingAfterFailedLoad(device: DeviceInfo) {
        runCatching { leavePlayback(device) }
            .onFailure { Log.w(TAG, "resume recording after failed load: ${it.message}") }
    }

    private fun showLoaded(
        device: DeviceInfo,
        videos: List<MediaFile>,
        photos: List<MediaFile>,
        sdInfo: AllwinnerSdInfo?,
    ) {
        Log.i(TAG, "load: ${videos.size} videos, ${photos.size} photos, sdInfo=$sdInfo")
        _uiState.value = MediaUiState.Loaded(videos, photos, sdInfo)
        listedDevice = device
        idleExited = false
        scheduleIdleExit()
    }

    /** Trafy Uno: a thumbnail landed in the cache after the list was shown. */
    private fun applyGpThumb(req: GeneralplusMediaRepository.GpThumbRequest) {
        _uiState.update { state ->
            if (state !is MediaUiState.Loaded) return@update state
            // Match path AND name: a refresh may have moved another recording
            // onto this file index in the meantime.
            fun List<MediaFile>.withThumb() = map {
                if (it.path == req.path && it.name == req.name)
                    it.copy(thumbnailUrl = req.thumbnailUrl) else it
            }
            state.copy(videos = state.videos.withThumb(), photos = state.photos.withThumb())
        }
    }

    /**
     * Trafy Uno file indices are positions on the card: once the cam records
     * again (idle exit, playback exit) and loops over old clips, the index a
     * stale tile carries can point at a different recording. Before acting on
     * a tile, wait for any in-flight refresh and look the recording up again
     * by name.
     *
     * Null when the recording is gone; [MediaUserMessage.FileGone] has then
     * been sent if the refreshed list is on screen. If the refresh itself
     * failed the screen shows its error and the caller just gives up.
     */
    private suspend fun currentGpFile(file: MediaFile): MediaFile? {
        // Wait for the list, not for loadJob: on the Uno that job goes on
        // fetching thumbnails, and those step aside for this very request.
        val state = _uiState.first {
            it !is MediaUiState.Loading && !(it is MediaUiState.Loaded && it.refreshing)
        } as? MediaUiState.Loaded ?: return null
        val all = state.videos + state.photos
        val found = all.firstOrNull { it.path == file.path && it.name == file.name }
            ?: all.firstOrNull { it.name == file.name }
        if (found == null) {
            Log.w(TAG, "${file.name} is no longer on the card")
            _userMessages.emit(MediaUserMessage.FileGone)
        }
        return found
    }

    fun reload() {
        val device = loadedDevice ?: return
        loadedDevice = null
        load(device)
    }

    fun delete(file: MediaFile) {
        val device = loadedDevice ?: return
        viewModelScope.launch {
            val target = if (device.protocol == ChipsetProtocol.GENERALPLUS) {
                currentGpFile(file) ?: return@launch   // already gone from the card
            } else file
            val ok = deleteFile(device, target)
            if (ok) {
                val current = _uiState.value as? MediaUiState.Loaded ?: return@launch
                _uiState.value = current.copy(
                    videos = current.videos.filter { it.path != target.path },
                    photos = current.photos.filter { it.path != target.path },
                )
                // Uno indices are card positions, so the clips after the deleted
                // one may have moved down a slot: re-read the list (in place)
                // rather than act on indices that may now be off by one.
                if (device.protocol == ChipsetProtocol.GENERALPLUS && loadedDevice == device) {
                    loadedDevice = null
                    load(device)
                }
            }
        }
    }

    /** Cancels an in-progress download and deletes the partial file. */
    fun cancelDownload(fileName: String) {
        downloadJobs[fileName]?.cancel()
    }

    /**
     * Downloads a file from the camera.
     * For GeneralPlus: streams via GPSOCKET GetRawData with live progress + speed.
     * For all others: streams via HTTP (indeterminate progress).
     * Partial files are deleted on cancellation or failure.
     */
    fun download(file: MediaFile) {
        if (_downloading.value.contains(file.name)) return   // already in progress
        val device  = loadedDevice ?: return
        if (device.protocol == ChipsetProtocol.ALLWINNER_V853) {
            downloadAllwinner(file)
            return
        }
        val dir     = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        // A dated clip's name is its recording time, so an existing file of
        // that name is the same clip and is replaced. A clip with no known date
        // can share its name with another drive's (report #50): never write
        // over that one.
        val outFile = if (file.dateUnknown) unusedFile(dir, file.name) else File(dir, file.name)

        val job = viewModelScope.launch {
            _downloading.value = _downloading.value + file.name
            Log.i(TAG, "download: start ${file.name}")
            var completed = false
            try {
                withContext(Dispatchers.IO) {
                    dir.mkdirs()
                    if (device.protocol == ChipsetProtocol.GENERALPLUS) {
                        val current = currentGpFile(file)
                            ?: throw Exception("${file.name} is not in the current list")
                        val fileIndex = GeneralplusMediaRepository.fileIndexOf(current.path)
                        if (fileIndex < 0) throw Exception("Invalid GP file path: ${current.path}")
                        _downloadProgress.value = _downloadProgress.value +
                                (file.name to DownloadState(0, 0f, 0f, 0f))
                        val ok = gpRepo.downloadFile(
                            device.protocol.deviceIp, fileIndex, outFile
                        ) { received, total ->
                            val now  = System.currentTimeMillis()
                            val prev = speedSamples[file.name]
                            val speed = if (prev != null && now > prev.second) {
                                val dtSec = (now - prev.second) / 1000f
                                ((received - prev.first) / dtSec) / (1024f * 1024f)
                            } else 0f
                            speedSamples[file.name] = Pair(received, now)
                            _downloadProgress.value = _downloadProgress.value + (file.name to
                                DownloadState(
                                    pct           = ((received * 100L) / total).toInt().coerceIn(0, 100),
                                    receivedMb    = received / (1024f * 1024f),
                                    totalMb       = total    / (1024f * 1024f),
                                    speedMbPerSec = speed,
                                ))
                        }
                        if (!ok) throw Exception("GetRawData returned no data")
                    } else {
                        // HiSilicon-family / Easytech: use the streaming
                        // helper that surfaces per-buffer progress, so the
                        // MediaFileCard shows size / speed / percent
                        // instead of the indeterminate "Downloading…"
                        // spinner. Same Content-Length-based total the GP
                        // path uses.
                        _downloadProgress.value = _downloadProgress.value +
                                (file.name to DownloadState(0, 0f, 0f, 0f))
                        httpDownloadToFile(file.httpUrl, outFile) { received, total ->
                            val now  = System.currentTimeMillis()
                            val prev = speedSamples[file.name]
                            val speed = if (prev != null && now > prev.second) {
                                val dtSec = (now - prev.second) / 1000f
                                ((received - prev.first) / dtSec) / (1024f * 1024f)
                            } else 0f
                            speedSamples[file.name] = Pair(received, now)
                            val pct = if (total > 0L)
                                ((received * 100L) / total).toInt().coerceIn(0, 100)
                            else 0
                            val totalMb = if (total > 0L) total / (1024f * 1024f) else 0f
                            _downloadProgress.value = _downloadProgress.value + (file.name to
                                DownloadState(
                                    pct           = pct,
                                    receivedMb    = received / (1024f * 1024f),
                                    totalMb       = totalMb,
                                    speedMbPerSec = speed,
                                ))
                        }
                    }
                }
                completed = true
                Log.i(TAG, "download: saved to ${outFile.absolutePath}")
                MediaScannerConnection.scanFile(
                    getApplication(), arrayOf(outFile.absolutePath), null, null
                )
                _userMessages.emit(MediaUserMessage.DownloadComplete(file.name))
            } catch (e: CancellationException) {
                Log.i(TAG, "download cancelled: ${file.name}")
                throw e                          // re-throw so the coroutine cancels properly
            } catch (e: Exception) {
                Log.e(TAG, "download failed: ${e.message}")
            } finally {
                _downloading.value      = _downloading.value - file.name
                _downloadProgress.value = _downloadProgress.value - file.name
                speedSamples.remove(file.name)
                downloadJobs.remove(file.name)
                if (!completed && outFile.exists()) outFile.delete()
            }
        }
        downloadJobs[file.name] = job
    }

    // ── Local-file lookup helper ───────────────────────────────────

    /**
     * Returns the absolute path of the downloaded local copy of [file] when
     * present in user's Downloads dir, or null when the user hasn't
     * downloaded this clip yet. The Play action prefers local playback
     * over a fresh cam stream when a downloaded copy exists.
     */
    fun localDownloadedFile(file: MediaFile): File? {
        // Without a real date the name doesn't identify the recording, so a
        // file of that name may be another drive's: stream it from the cam.
        if (file.dateUnknown) return null
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val candidate = File(dir, file.name)
        return candidate.takeIf { it.exists() && it.length() > 0L }
    }


    /** [name] in [dir], or "name (2).ext", "name (3).ext"… when it's taken. */
    private fun unusedFile(dir: File, name: String): File {
        val first = File(dir, name)
        if (!first.exists()) return first
        val base = name.substringBeforeLast('.')
        val ext  = name.substringAfterLast('.', "")
        var n = 2
        while (true) {
            val candidate = File(dir, if (ext.isEmpty()) "$base ($n)" else "$base ($n).$ext")
            if (!candidate.exists()) return candidate
            n++
        }
    }

    /**
     * HTTP streaming download with progress reporting. Uses the same
     * [DashcamHttpClient.openStream] path as the plain [download] function so
     * it inherits the dashcam-Wi-Fi process binding. `total` is taken from
     * Content-Length when present; otherwise it's reported as -1 and the
     * caller should treat progress as indeterminate.
     */
    private suspend fun httpDownloadToFile(
        url: String,
        outFile: File,
        onProgress: (received: Long, total: Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val body = DashcamHttpClient.openStream(url) ?: throw Exception("Failed to open stream")
        var received = 0L
        var total = -1L
        body.use { responseBody ->
            total = responseBody.contentLength()  // -1 if unknown
            Log.i(TAG, "httpDownloadToFile: Content-Length=$total")
            val input  = responseBody.byteStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            outFile.outputStream().use { output ->
                var n: Int
                while (input.read(buffer).also { n = it } != -1) {
                    ensureActive()
                    output.write(buffer, 0, n)
                    received += n
                    onProgress(received, total)
                }
            }
        }
        Log.i(TAG, "httpDownloadToFile: received=$received bytes, file=${outFile.length()}")
        // If the server advertised a content length and we got less, the cam
        // dropped the connection mid-stream — common on G3518 firmware when
        // it's also serving thumbnails or recording. The truncated MP4 has
        // valid moov but missing mdat trailing data, which causes the offline
        // processor's decoder to hit EOS after a handful of frames and write
        // a 0-second output. Surface as an error so the user can retry.
        if (total > 0 && received < total) {
            throw Exception("Download truncated: got $received of $total bytes — camera likely dropped the connection. Try again.")
        }
    }

    /**
     * Prepares the GeneralPlus camera to play back a specific file over RTSP,
     * then emits [GeneralplusMediaRepository.RTSP_URL] to [playbackUri].
     * No-op for non-GeneralPlus devices (those open httpUrl directly in the UI).
     */
    fun playFile(file: MediaFile) {
        val device = loadedDevice ?: return
        if (device.protocol != ChipsetProtocol.GENERALPLUS) return
        viewModelScope.launch {
            _isPreparingPlayback.value = true
            try {
                val current = currentGpFile(file) ?: return@launch
                val fileIndex = GeneralplusMediaRepository.fileIndexOf(current.path)
                if (fileIndex < 0) return@launch
                // The cam sometimes drops the first control session right after
                // a mode switch; one retry clears most of those.
                var ok = gpRepo.preparePlayback(device.protocol.deviceIp, fileIndex)
                if (!ok) {
                    Log.w(TAG, "playFile: preparePlayback failed — retrying once")
                    kotlinx.coroutines.delay(1_000L)
                    ok = gpRepo.preparePlayback(device.protocol.deviceIp, fileIndex)
                }
                if (ok) {
                    _playbackUri.value = GeneralplusMediaRepository.RTSP_URL
                    Log.i(TAG, "playFile: ready — emitting RTSP URL")
                } else {
                    Log.e(TAG, "playFile: preparePlayback failed")
                    _userMessages.emit(MediaUserMessage.PlaybackFailed)
                }
            } finally {
                _isPreparingPlayback.value = false
            }
        }
    }

    /**
     * The RTSP player gave up (stream never started or was refused). Close the
     * overlay, release the cam's playback mode and tell the user — otherwise
     * they are left on an endless spinner.
     */
    fun onPlaybackStreamFailed() {
        if (_playbackUri.value == null) return
        Log.e(TAG, "onPlaybackStreamFailed: RTSP player could not start")
        clearPlaybackUri()
        viewModelScope.launch { _userMessages.emit(MediaUserMessage.PlaybackFailed) }
    }

    /** Clears [playbackUri] and tells the camera to stop file playback. */
    fun clearPlaybackUri() {
        _playbackUri.value = null
        val device = loadedDevice ?: return
        if (device.protocol == ChipsetProtocol.GENERALPLUS) {
            viewModelScope.launch { gpRepo.exitPlayback(device.protocol.deviceIp) }
        }
    }

    /**
     * App went to background while on the Media tab — exit playback so the
     * cam can resume recording. We deliberately don't clear [loadedDevice]
     * so [onForeground] can detect this and re-fetch instead of being a
     * no-op.
     */
    fun onBackground() {
        val device = loadedDevice ?: return
        if (pausedForBackground) return
        Log.i(TAG, "onBackground: exiting playback so cam can record")
        pausedForBackground = true
        idleJob?.cancel()
        idleJob = null
        // cleanupScope — NOT viewModelScope — because ON_STOP is often
        // followed by activity destruction within a second, which cancels
        // viewModelScope mid-chain. A cancelled `leavePlayback` releases
        // the cam-cleanup mutex without completing the rec=1 resume,
        // leaving the cam paused. cleanupScope survives activity death so
        // the chain runs to completion.
        cleanupScope.launch {
            kotlinx.coroutines.withTimeoutOrNull(8_000L) { leavePlayback(device) }
        }
    }

    /**
     * App came back to foreground. If we were paused for background, re-fetch
     * the file list (which also flips the cam back to PLAYBACK mode for the
     * GP/HiDVR firmwares). No-op on initial composition — that case is handled
     * by [MediaScreen]'s `LaunchedEffect(device)` which already calls [load].
     */
    fun onForeground() {
        if (!pausedForBackground) return
        pausedForBackground = false
        val device = loadedDevice ?: return
        Log.i(TAG, "onForeground: re-entering playback (refresh)")
        loadedDevice = null
        load(device)
    }

    /**
     * Called from the Media screen on every user touch. Resets the idle
     * watchdog; if the watchdog has already put the cam back in RECORD mode,
     * re-fetches files (which also flips the cam to PLAYBACK).
     */
    fun reportInteraction() {
        val device = loadedDevice ?: return
        if (idleExited) {
            idleExited = false
            Log.i(TAG, "reportInteraction: re-entering playback after idle exit")
            // Force a fresh fetch — clears loadedDevice so load() doesn't take the
            // already-loaded fast path. fetchFiles also re-sends SetMode(PLAYBACK).
            loadedDevice = null
            load(device)
        } else {
            scheduleIdleExit()
        }
    }

    private fun scheduleIdleExit() {
        idleJob?.cancel()
        idleJob = viewModelScope.launch {
            delay(IDLE_PLAYBACK_TIMEOUT_MS)
            // Don't exit if active work needs PLAYBACK mode. Re-arm and probe again.
            // A listing in flight is the most subtle case — the cam must stay in
            // PLAYBACK for getdirfilecount, otherwise it returns -2222. (Not
            // loadJob: on the Uno it carries on with thumbnails after the list,
            // and those step aside for the exit.)
            val state = _uiState.value
            if (state !is MediaUiState.Loaded || state.refreshing ||
                downloading.value.isNotEmpty() ||
                _playbackUri.value != null ||
                _allwinnerPlaybackUri.value != null ||
                allwinnerStreamActive
            ) {
                scheduleIdleExit()
                return@launch
            }
            val device = loadedDevice ?: return@launch
            Log.i(TAG, "idle ${IDLE_PLAYBACK_TIMEOUT_MS / 1000}s — auto-exiting playback so cam can record")
            idleExited = true
            leavePlayback(device)
        }
    }

    fun onLeave() {
        val device = loadedDevice ?: return
        Log.d(TAG, "onLeave: for ${device.protocol.deviceIp}")
        idleJob?.cancel()
        idleJob = null
        idleExited = false
        pausedForBackground = false
        // Drop any playback-overlay state held in this VM. Without this, a
        // user who hit a bottom-tab (instead of the in-overlay back arrow)
        // would leave the GP RTSP URL — or Allwinner stream URL, or the
        // "preparing" spinner — in the StateFlow. On the next Media-tab
        // visit (possibly after switching to a DIFFERENT cam), the stale
        // overlay would re-mount, paint its black backdrop + spinner +
        // BoundingBoxOverlay HUD chrome, and try to stream from the old
        // cam's IP over the new cam's Wi-Fi — forever buffering.
        _playbackUri.value          = null
        _allwinnerPlaybackUri.value = null
        _isPreparingPlayback.value  = false
        // Launch the cleanup on an application-scoped supervisor so the cam
        // exit-playback / exit-settings call survives the activity dying.
        // viewModelScope would cancel the in-flight HTTP if the user kills
        // the app from the Media tab, leaving the cam stuck on its own
        // "continue in app" banner until power-cycled.
        cleanupScope.launch {
            kotlinx.coroutines.withTimeoutOrNull(8_000L) { leavePlayback(device) }
        }
        // Allwinner uses a single-stream busy guard (see startAllwinnerStream).
        // If the user backs out of the Media tab while a stream is in-flight,
        // the playback overlay never appears so they have nothing to dismiss
        // — the guard stays true and the next tap fails with BusyPlayback.
        // Cancel any active job and clear the guard on tab leave.
        if (allwinnerStreamActive) {
            Log.i(TAG, "onLeave: cancelling active Allwinner stream")
            allwinnerStreamJob?.cancel()
            allwinnerStreamJob = null
            _allwinnerPlaybackUri.value = null
            allwinnerStreamActive = false
        }
        // Invalidate the cached file list so the next visit re-probes the camera.
        // Other tabs (Live switching camera channels, Settings changing modes) can
        // mutate device state between visits — cheaper to re-fetch than stay stale.
        loadedDevice = null
    }

    // ── Repository dispatch ────────────────────────────────────────────────

    private suspend fun enterPlayback(device: DeviceInfo) {
        when (device.protocol) {
            ChipsetProtocol.GENERALPLUS -> {
                /* fetchFiles handles mode switching within its own session */
            }
            ChipsetProtocol.EEASYTECH      -> eeasyRepo.enterPlayback(device.protocol.deviceIp)
            ChipsetProtocol.ALLWINNER_V853 -> { /* session stays live; device records concurrently */ }
            // MStar lists the album over Config.cgi while recording; no stop needed.
            ChipsetProtocol.MSTAR          -> { /* no-op; cam records concurrently */ }
            // Register + pause in the order the firmware needs (report #45).
            else                           -> hiDvrRepo.pauseRecording(device.protocol.deviceIp, device.clientIp)
        }
    }

    private suspend fun leavePlayback(device: DeviceInfo) {
        when (device.protocol) {
            ChipsetProtocol.GENERALPLUS    -> gpRepo.exitPlayback(device.protocol.deviceIp)
            ChipsetProtocol.EEASYTECH      -> eeasyRepo.exitPlayback(device.protocol.deviceIp)
            ChipsetProtocol.ALLWINNER_V853 -> { /* no-op; see enterPlayback */ }
            ChipsetProtocol.MSTAR          -> { /* no-op; see enterPlayback */ }
            else                           -> hiDvrRepo.startRecording(device.protocol.deviceIp)
        }
    }

    private suspend fun fetchVideos(device: DeviceInfo): List<MediaFile> =
        when (device.protocol) {
            ChipsetProtocol.EEASYTECH      -> eeasyRepo.fetchVideos(device.protocol.deviceIp)
            ChipsetProtocol.ALLWINNER_V853 -> allwinnerRepo.fetchVideos(device.protocol.deviceIp)
            ChipsetProtocol.MSTAR          -> mstarRepo.fetchVideos(device.protocol.deviceIp)
            else                           -> hiDvrRepo.fetchVideos(device.protocol.deviceIp, device.clientIp)
        }

    private suspend fun fetchPhotos(device: DeviceInfo): List<MediaFile> =
        when (device.protocol) {
            ChipsetProtocol.EEASYTECH      -> eeasyRepo.fetchPhotos(device.protocol.deviceIp)
            ChipsetProtocol.ALLWINNER_V853 -> allwinnerRepo.fetchPhotos(device.protocol.deviceIp)
            ChipsetProtocol.MSTAR          -> mstarRepo.fetchPhotos(device.protocol.deviceIp)
            else                           -> hiDvrRepo.fetchPhotos(device.protocol.deviceIp, device.clientIp)
        }

    private suspend fun deleteFile(device: DeviceInfo, file: MediaFile): Boolean =
        when (device.protocol) {
            ChipsetProtocol.GENERALPLUS -> {
                val fileIndex = GeneralplusMediaRepository.fileIndexOf(file.path)
                if (fileIndex < 0) false
                else gpRepo.deleteFile(device.protocol.deviceIp, fileIndex)
            }
            ChipsetProtocol.EEASYTECH      -> eeasyRepo.deleteFile(device.protocol.deviceIp, file)
            // Allwinner firmware has no delete protocol — the OEM app's UI lacks a
            // delete button too. MediaScreen hides the delete option entirely, so
            // this branch is defensive only.
            ChipsetProtocol.ALLWINNER_V853 -> false
            ChipsetProtocol.MSTAR          -> mstarRepo.deleteFile(device.protocol.deviceIp, file)
            else                           -> hiDvrRepo.deleteFile(device.protocol.deviceIp, file)
        }

    // ── Allwinner RTP2P playback ──────────────────────────────────────────
    //
    // Recorded files on the Allwinner V853 are not accessible via HTTP or any file
    // copy protocol — the only transport exposed by the firmware is RTP2P, the same
    // UDP session used for live preview. We treat it as a blocking stream: open,
    // drain UDP payloads into a temp .ts file, hand IjkPlayer the growing file once
    // it has enough bytes to start decoding.
    //
    // The underlying payload is almost certainly a re-encoded/proxied version of
    // the original .ts (the OEM app itself is unreliable here — it "gets stuck").
    // This is therefore best-effort: we try to give the user *something* playable.

    /** Starts RTP2P streaming of [file] to a temp cache file, emits its URI once buffered. */
    fun startAllwinnerStream(file: MediaFile) {
        val device = loadedDevice ?: return
        if (device.protocol != ChipsetProtocol.ALLWINNER_V853) return
        if (allwinnerStreamActive) {
            Log.w(TAG, "startAllwinnerStream: BUSY — active job=${allwinnerStreamJob?.isActive} " +
                "uri=${_allwinnerPlaybackUri.value}; emitting BusyPlayback for ${file.name}")
            viewModelScope.launch { _userMessages.emit(MediaUserMessage.BusyPlayback) }
            return
        }
        Log.i(TAG, "startAllwinnerStream: ${file.name}")
        allwinnerStreamActive = true
        _allwinnerPlaybackUri.value = null

        allwinnerStreamJob = viewModelScope.launch {
            // Stream MPEG-TS over loopback HTTP — same plumbing as the Live
            // tab. file:// URLs would freeze the moment FFmpeg caught up to
            // the writer (read() returns 0 at EOF on a regular file); HTTP
            // keeps the socket open and FFmpeg keeps reading until we close.
            val tsServer = tr.trafy.kamera.data.allwinner.LiveTsHttpServer()
            val tsOut = object : java.io.OutputStream() {
                override fun write(b: Int) { tsServer.write(byteArrayOf(b.toByte())) }
                override fun write(buf: ByteArray, off: Int, len: Int) {
                    if (off == 0 && len == buf.size) tsServer.write(buf)
                    else tsServer.write(buf.copyOfRange(off, off + len))
                }
                override fun flush() { tsServer.flush() }
                override fun close() { tsServer.close() }
            }
            try {
                val ok = streamAllwinnerFile(
                    deviceIp = device.protocol.deviceIp,
                    file     = file,
                    tsOut    = tsOut,
                    onBuffered = { _allwinnerPlaybackUri.value = tsServer.url },
                    progress = null,
                )
                if (!ok && _allwinnerPlaybackUri.value == null) {
                    _userMessages.emit(MediaUserMessage.PlaybackFailed)
                }
            } finally {
                allwinnerStreamActive = false
                try { tsServer.close() } catch (_: Exception) {}
            }
        }
    }

    /** Stops the active Allwinner playback stream. The HTTP server bound by
     *  [startAllwinnerStream] is closed in that coroutine's `finally` block
     *  when the cancellation propagates. */
    fun stopAllwinnerStream() {
        allwinnerStreamJob?.cancel()
        allwinnerStreamJob = null
        _allwinnerPlaybackUri.value = null
        allwinnerStreamActive = false
    }

    private fun downloadAllwinner(file: MediaFile) {
        val device = loadedDevice ?: return
        if (allwinnerStreamActive) {
            viewModelScope.launch { _userMessages.emit(MediaUserMessage.BusyPlayback) }
            return
        }
        allwinnerStreamActive = true
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val outFile = File(dir, "Allwinner_${file.name}")

        val job = viewModelScope.launch {
            _downloading.value = _downloading.value + file.name
            Log.i(TAG, "downloadAllwinner: start ${file.name} → ${outFile.absolutePath}")
            _downloadProgress.value = _downloadProgress.value +
                (file.name to DownloadState(0, 0f, 0f, 0f))
            var completed = false
            try {
                withContext(Dispatchers.IO) { dir.mkdirs() }
                val totalBytes = file.sizeBytes ?: 0L
                val tsOut = java.io.BufferedOutputStream(java.io.FileOutputStream(outFile))
                val ok = streamAllwinnerFile(
                    deviceIp = device.protocol.deviceIp,
                    file     = file,
                    tsOut    = tsOut,
                    onBuffered = null,
                    progress = { received ->
                        val now = System.currentTimeMillis()
                        val prev = speedSamples[file.name]
                        val speed = if (prev != null && now > prev.second) {
                            val dtSec = (now - prev.second) / 1000f
                            ((received - prev.first) / dtSec) / (1024f * 1024f)
                        } else 0f
                        speedSamples[file.name] = Pair(received, now)
                        val pct = if (totalBytes > 0L) {
                            ((received * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        } else 0
                        _downloadProgress.value = _downloadProgress.value + (file.name to
                            DownloadState(
                                pct           = pct,
                                receivedMb    = received / (1024f * 1024f),
                                totalMb       = if (totalBytes > 0L) totalBytes / (1024f * 1024f) else 0f,
                                speedMbPerSec = speed,
                            ))
                    },
                )
                if (!ok) throw Exception("RTP2P produced no data")
                completed = true
                Log.i(TAG, "downloadAllwinner: saved ${outFile.length()} bytes to ${outFile.absolutePath}")
                MediaScannerConnection.scanFile(
                    getApplication(), arrayOf(outFile.absolutePath), null, null
                )
                _userMessages.emit(MediaUserMessage.DownloadComplete(file.name))
            } catch (e: CancellationException) {
                Log.i(TAG, "downloadAllwinner cancelled: ${file.name}")
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "downloadAllwinner failed: ${e.message}")
                _userMessages.emit(MediaUserMessage.DownloadFailed)
            } finally {
                _downloading.value      = _downloading.value - file.name
                _downloadProgress.value = _downloadProgress.value - file.name
                speedSamples.remove(file.name)
                downloadJobs.remove(file.name)
                allwinnerStreamActive = false
                if (!completed && outFile.exists()) outFile.delete()
            }
        }
        downloadJobs[file.name] = job
    }

    /**
     * Shared RTP2P pipeline for both playback and download. Each H.264 access
     * unit emitted by [AllwinnerRtp2pClient] is wrapped in MPEG-TS via
     * [tr.trafy.kamera.data.allwinner.MpegTsMuxer] and pushed
     * to [tsOut] — IjkPlayer's lite FFmpeg only ships the mpegts demuxer, so
     * raw H.264 wouldn't play. Returns true iff at least one frame arrived.
     *
     * EOF heuristic: 3 s of RX inactivity after ≥1 packet OR `max(60 s,
     * duration × 4)` absolute ceiling (duration parsed from filename). The
     * cam doesn't cleanly EOF — same firmware behaviour the OEM app hits.
     */
    private suspend fun streamAllwinnerFile(
        deviceIp: String,
        file: MediaFile,
        tsOut: java.io.OutputStream,
        onBuffered: (() -> Unit)?,
        progress: ((Long) -> Unit)?,
    ): Boolean = withContext(Dispatchers.IO) {
        val session = allwinnerRepo.session(deviceIp)
        if (session == null) {
            Log.w(TAG, "streamAllwinnerFile: no Allwinner session available")
            return@withContext false
        }
        val camid = AllwinnerMediaRepository.cameraIdFromName(file.name)
        // Prefer the cam-reported mtime; falling back to a filename parse only
        // when the listing didn't include it. Sending the wrong value puts the
        // cam into a degraded mode that drops most audio frames (verified
        // against a CloudSpirit PCAP — the OEM uses mtime here).
        val epoch = file.mtimeEpoch ?: parseEpochFromFileName(file.name)
        val durationSec = AllwinnerMediaRepository.parseDurationSecondsFromName(file.name)
        // If the device never sends the first packet within INITIAL_RX_TIMEOUT_MS,
        // the session is a dud — same firmware bug the OEM app hits. Fail fast so
        // the user gets immediate feedback instead of a 4-minute timeout.
        val hardCeilingMs = maxOf(60_000L, durationSec * 4_000L)
        Log.i(TAG, "streamAllwinnerFile: ${file.name} camid=$camid epoch=$epoch " +
                "durationSec=$durationSec ceiling=${hardCeilingMs}ms " +
                "initialRxTimeout=${INITIAL_RX_TIMEOUT_MS}ms")

        val client = AllwinnerRtp2pClient.open(session, camid, file.name, epoch)
            ?: return@withContext false

        val receivedBytes = AtomicLong(0)
        val packetsSeen = AtomicInteger(0)
        var bufferedEmitted = false
        val started = System.currentTimeMillis()
        val lastRxTime = AtomicLong(started)
        val muxer = tr.trafy.kamera.data.allwinner.MpegTsMuxer(tsOut)
        var videoCount = 0
        var audioCount = 0
        var audioBytes = 0L
        var audioFrames = 0
        try {
            coroutineScope {
                // Watchdog: cancel this scope if (a) no packet within INITIAL_RX_TIMEOUT_MS,
                // (b) no packet for EOF_IDLE_MS after the first one, or (c) the hard ceiling
                // is hit. The collect loop can't self-terminate when nothing arrives because
                // its checks run only on packet reception.
                val watchdog = launch {
                    while (isActive) {
                        delay(500L)
                        val elapsed = System.currentTimeMillis() - started
                        val idle    = System.currentTimeMillis() - lastRxTime.get()
                        val n = packetsSeen.get()
                        if (n == 0 && elapsed >= INITIAL_RX_TIMEOUT_MS) {
                            Log.w(TAG, "watchdog: no packets in ${elapsed}ms — device refused to stream")
                            break
                        }
                        if (elapsed >= hardCeilingMs) {
                            Log.i(TAG, "watchdog: hard ceiling ${elapsed}ms, $n packets")
                            break
                        }
                        if (n > 0 && idle >= EOF_IDLE_MS) {
                            Log.i(TAG, "watchdog: idle ${idle}ms after $n packets, assuming EOF")
                            break
                        }
                    }
                    // Close the socket so the blocked receive() returns and collect exits.
                    try { client.close() } catch (_: Exception) {}
                }

                try {
                    client.packets().collect { sample ->
                        // Playback mode: each video "frame" the cam ships is
                        // actually a multi-AU chunk (the inner-segment framing
                        // only marks the video stream once, not per-AU); each
                        // audio chunk may carry several ADTS frames. The muxer
                        // wants one AU and one ADTS frame per call, so split
                        // before handing over.
                        val payload = sample.data
                        when (sample) {
                            is tr.trafy.kamera.data.allwinner.AllwinnerRtp2pClient.Sample.Video -> {
                                videoCount++
                                val aus = tr.trafy.kamera.data.allwinner
                                    .splitAnnexBIntoAccessUnits(payload)
                                for (au in aus) muxer.writeFrame(au)
                                if (videoCount <= 3) {
                                    Log.d(TAG, "rx V #$videoCount len=${payload.size}" +
                                        " firstBytes=${payload.take(16).joinToString("") { "%02x".format(it) }}")
                                }
                            }
                            is tr.trafy.kamera.data.allwinner.AllwinnerRtp2pClient.Sample.Audio -> {
                                audioCount++
                                audioBytes += payload.size
                                val frames = tr.trafy.kamera.data.allwinner
                                    .splitAdtsFrames(payload)
                                audioFrames += frames.size
                                for (f in frames) muxer.writeAdtsFrame(f)
                                if (audioCount <= 3) {
                                    Log.d(TAG, "rx A #$audioCount len=${payload.size} adtsFrames=${frames.size}" +
                                        " firstBytes=${payload.take(16).joinToString("") { "%02x".format(it) }}")
                                }
                            }
                        }
                        muxer.flush()
                        val total = receivedBytes.addAndGet(payload.size.toLong())
                        val n = packetsSeen.incrementAndGet()
                        lastRxTime.set(System.currentTimeMillis())
                        progress?.invoke(total)

                        if (!bufferedEmitted && onBuffered != null &&
                            (total >= BUFFERED_EMIT_BYTES ||
                             System.currentTimeMillis() - started >= BUFFERED_EMIT_DELAY_MS)
                        ) {
                            bufferedEmitted = true
                            onBuffered()
                        }
                    }
                } finally {
                    watchdog.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "streamAllwinnerFile: collect failed: ${e.message}")
        } finally {
            try { tsOut.close() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
        }
        val finalCount = packetsSeen.get()
        Log.i(TAG, "streamAllwinnerFile: done, $finalCount packets, ${receivedBytes.get()} bytes" +
            " (V=$videoCount A=$audioCount audioBytes=$audioBytes adtsFrames=$audioFrames)")
        if (finalCount == 0) {
            Log.w(TAG, "streamAllwinnerFile: device refused to stream (0 packets received)")
        }
        finalCount > 0
    }

    private fun parseEpochFromFileName(name: String): Long {
        if (name.length < 15) return 0L
        val first = name[0]
        if (first != 'F' && first != 'B' && first != 'f' && first != 'b') return 0L
        val stamp = name.substring(1, 15)
        if (!stamp.all { it.isDigit() }) return 0L
        return try {
            val y  = stamp.substring(0, 4).toInt()
            val mo = stamp.substring(4, 6).toInt()
            val d  = stamp.substring(6, 8).toInt()
            val h  = stamp.substring(8, 10).toInt()
            val mi = stamp.substring(10, 12).toInt()
            val s  = stamp.substring(12, 14).toInt()
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
            cal.clear()
            cal.set(y, mo - 1, d, h, mi, s)
            cal.timeInMillis / 1000L
        } catch (_: Exception) { 0L }
    }

}
