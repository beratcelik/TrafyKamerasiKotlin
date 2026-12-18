package tr.trafy.kamera.data.media

import android.net.Uri
import android.util.Log
import tr.trafy.kamera.data.generalplus.GeneralplusProtocol
import tr.trafy.kamera.data.generalplus.GeneralplusSession
import tr.trafy.kamera.data.model.MediaFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Fetches and manages media files on a GeneralPlus dashcam via the GPSOCKET protocol.
 *
 * All file operations use MODE_PLAYBACK (0x03) commands over TCP port 8081.
 *
 * ─── Fetch flow (single session) ──────────────────────────────────────────────
 *   SetMode(PLAYBACK) → GetFileCount → GetNameList pages → list handed to
 *   the screen ([fetchFiles] onListed) → GetThumbnail(fileIndex) for each
 *   uncached clip → cache JPEG to disk, all in the SAME session
 *
 * ─── Download flow ─────────────────────────────────────────────────────────────
 *   SetMode(PLAYBACK) → Stop(0x41) → GetRawData(fileIndex) →
 *   receive streaming ACK chunks until RIFF total size reached or NAK/timeout
 *   Note: first chunk may be ≤61440 bytes; partial-chunk EOF only for non-RIFF files.
 *
 * ─── Delete flow ───────────────────────────────────────────────────────────────
 *   SetMode(PLAYBACK) → Stop(0x41) → DeleteFile(fileIndex) → ACK = success, NAK = failure
 *
 * ─── Playback flow (opens RTSP in system player) ──────────────────────────────
 *   SetMode(PLAYBACK) → RestartStreaming → StartPlayback(fileIndex) →
 *   caller opens RTSP_URL in video player
 *
 * ─── GetNameList response structure (confirmed from PCAP) ──────────────────────
 *   Byte 0     : count (uint8) — number of entries that follow
 *   Per entry (13 bytes):
 *     Byte  0  : typeCode (e.g. 'A'=AVI, 'J'=JPG, 'L'=Locked AVI)
 *     Bytes 1–2: fileIndex (uint16 LE)
 *     Byte  3  : year – 2000  (e.g. 0x1a = 26 → 2026)
 *     Byte  4  : month
 *     Byte  5  : day
 *     Byte  6  : hour
 *     Byte  7  : minute
 *     Byte  8  : second
 *     Bytes 9–12: unknown (observed 0x00 0xe8 0x03 0x00)
 *
 * Reference: CamWrapper.java / PCAP PCAPdroid_01_Nis_18_13_49.pcap
 */
class GeneralplusMediaRepository(
    /** Silences the camera's own speaker while a clip plays on the phone (report #46). */
    private val speakerMute: GeneralplusSpeakerMute? = null,
) {

    /**
     * Thumbnail file names the cam NAKed or never answered, for the life of
     * this repository (the Media screen's ViewModel).
     * Skipped by later passes: an unfinalised clip whose GetThumbnail hangs
     * kills the session, so retrying it first on every listing would keep every
     * thumbnail below it from ever loading. The name carries index + timestamp,
     * so a new recording at that index is tried again.
     */
    private val failedThumbs: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    companion object {
        private const val TAG = "Trafy.GPMedia"

        /** Prefix used in MediaFile.path to identify GeneralPlus files. */
        const val GP_PATH_PREFIX = "gp://"

        /** RTSP URL served by the camera after StartPlayback over GPSOCKET. */
        val RTSP_URL = "rtsp://${GeneralplusSession.CAMERA_IP}:8080/?action=stream"

        /** The thumbnail phase gives up after this many SLOW failures back to back. */
        private const val MAX_THUMB_FAILURES_IN_A_ROW = 3

        /** A thumbnail failure slower than this means the cam is struggling, not a broken clip. */
        private const val THUMB_SLOW_FAILURE_MS = 1_000L

        /** Extracts the file index from a gp:// path. Returns -1 on invalid input. */
        fun fileIndexOf(path: String): Int =
            path.removePrefix(GP_PATH_PREFIX).toIntOrNull() ?: -1

        /**
         * The Uno's clock only survives short power cuts: after a day or two
         * unpowered it starts again at 2024-01-01 00:00:00 (office Uno,
         * 2026-12-18), and every recording until the app connects and sets the
         * clock is stamped with that. Nothing the Uno records for real can be
         * that old, so anything before this year has no known date (report #50).
         */
        private const val FIRST_REAL_YEAR = 2025

        fun hasUnknownDate(entry: GpFileEntry): Boolean = entry.year < FIRST_REAL_YEAR

        /**
         * Newest first, so the most recent footage tops the Media grid even
         * when the card holds hundreds of clips; ties (same second) fall back
         * to the higher file index. Clips without a known date go after the
         * dated ones, by file index: their 2024-01-01 stamps restart at every
         * power-up, so sorting by them would interleave separate drives.
         */
        fun sortForDisplay(entries: List<GpFileEntry>): List<GpFileEntry> =
            entries.sortedWith(
                compareBy<GpFileEntry> { hasUnknownDate(it) }
                    .thenByDescending { if (hasUnknownDate(it)) 0L else timeKey(it) }
                    .thenByDescending { it.fileIndex }
            )

        /** The recording time packed into one comparable long (YYYYMMDDhhmmss). */
        private fun timeKey(entry: GpFileEntry): Long =
            (((((entry.year * 100L + entry.month) * 100 + entry.day) * 100 +
                entry.hour) * 100 + entry.min) * 100 + entry.sec)

        /**
         * Constructs a filename like "2026_04_01_181126.avi" from a file entry.
         * File extension is inferred from the type code byte. A clip with no
         * known date also carries its file index ("2024_01_01_000118_17.avi"):
         * every power-up restarts the stamps, so two drives' clips would
         * otherwise share a name — and the name keys downloads, the local copy
         * Play prefers, and the saved file in Downloads (report #50).
         */
        fun buildFileName(entry: GpFileEntry): String {
            val ext = when (entry.typeCode.uppercaseChar()) {
                'A', 'V'      -> "avi"
                'J'           -> "jpg"
                'L', 'K'      -> "avi"   // Locked/event recording
                'S', 'O'      -> "avi"   // SOS recording
                'T'           -> "mov"   // Time-lapse
                'M', 'C', 'P' -> "mov"   // Various MOV types
                'm', 'l', 's', 't' -> "mp4"  // MP4 variants
                else          -> "avi"
            }
            val stamp = "%04d_%02d_%02d_%02d%02d%02d".format(
                entry.year, entry.month, entry.day,
                entry.hour, entry.min, entry.sec,
            )
            val index = if (hasUnknownDate(entry)) "_${entry.fileIndex}" else ""
            return "$stamp$index.$ext"
        }
    }

    // ── Public API ─────────────────────────────────────────────────────────────

    /**
     * Lists every recording and then fetches the thumbnails missing from
     * [thumbCacheDir], in ONE session.
     *
     * The list is handed to [onListed] as soon as it is read, before any
     * thumbnail: one GetThumbnail round trip per clip (0.4–0.8 s on the cam)
     * used to keep the whole Media screen on a spinner until every uncached
     * thumbnail had arrived — about a minute for 100 clips, which users read as
     * the app freezing (report #43). Thumbnails then arrive through [onThumb].
     *
     * They stay in this session on purpose. The firmware tears a closed
     * connection down 5–7 s after it closes, and a session active at that
     * moment gets corrupted or the cam switches itself off (found on iOS,
     * where GpSessionCoordinator waits 10 s between connections). A separate
     * thumbnail session opened right after the listing one did exactly that
     * on the office Uno.
     *
     * Returns [GpFetchResult.Files] on success, [GpFetchResult.NoReadableFiles]
     * when the cam rejects GetFileCount, or null if the session fails before
     * the list is read.
     */
    suspend fun fetchFiles(
        thumbCacheDir: File,
        deviceIp: String,
        onListed: suspend (GpFetchResult.Files) -> Unit = {},
        onThumb: (GpThumbRequest) -> Unit = {},
    ): GpFetchResult? {
        Log.i(TAG, "fetchFiles: $deviceIp")
        // A Live→Media switch while enterLive is still authenticating lets
        // exitLive run first, so enterLive then parks a held live socket that
        // nobody releases. The cam serves one control session at a time —
        // drop any such leftover before opening the listing session.
        GeneralplusSession.releaseHeldSession()

        return GeneralplusSession.withSession { send, sendPacket, receive ->

            // The app died mid-clip last time: give the camera its speaker back.
            speakerMute?.restore(sendPacket, receive)

            // 1. Switch to Playback mode
            sendPacket(GeneralplusProtocol.buildSetMode(0, GeneralplusProtocol.DEVICE_MODE_PLAYBACK))
            // Consume the SetMode ACK (cmdId=0x00) if it arrives; skip otherwise.
            receive(GeneralplusProtocol.CMD_SET_MODE)

            // 2. GetFileCount
            send(GeneralplusProtocol.MODE_PLAYBACK, GeneralplusProtocol.CMD_PLAYBACK_GET_COUNT)
            val countResp = receive(GeneralplusProtocol.CMD_PLAYBACK_GET_COUNT)
            if (countResp == null) {
                // The cam NAKs GetFileCount when the card holds no readable
                // recording: either it is empty (just formatted / first clip
                // not closed yet) or the cam can't read it — the SD fault of
                // reports #32/#37, where recording also starts and dies within
                // seconds. Distinct from a dropped session, so the screen can
                // say what to do instead of a bare "couldn't load".
                Log.e(TAG, "GetFileCount NAK — no readable recordings on the card")
                return@withSession GpFetchResult.NoReadableFiles
            }
            if (countResp.data.size < 2) {
                Log.e(TAG, "GetFileCount failed: short response")
                return@withSession null
            }
            val fileCount = ByteBuffer.wrap(countResp.data, 0, 2)
                .order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            Log.i(TAG, "GetFileCount: $fileCount files")
            if (fileCount == 0) return@withSession GpFetchResult.Files(emptyList(), emptyList())

            // 3. GetNameList — paginate until all `fileCount` files are collected.
            //    Wire format reverse-engineered from libviigoplus.so
            //    (C_GetPlaybackNameListCmd ctor + HandleAck): the 3-byte request
            //    param is [flag(1B)][startIdx(2B LE)], and each ACK payload is
            //    [count(1B)][entries(13B each)] — the cam returns ≤16 files per
            //    page and does NOT echo the base index (the client tracks it).
            //
            //    CRITICAL: flag=0x01 tells the cam "(re)start from index 0" and it
            //    IGNORES startIdx; flag=0x00 tells it "return the page AFTER
            //    startIdx" — startIdx is exclusive, the index of the last file the
            //    client already has. So the first page is fetched with flag=1 and
            //    every later page with flag=0 + startIdx = last fileIndex received.
            //    The old code sent flag=1 on every call, so the cam always replied
            //    with the same first 16 files — hours of driving surfaced as "only
            //    ~15 minutes recorded" (bug report #2). Confirmed live on a CarDVR
            //    cam: 165 files reported, only 16 ever listed.
            //    The #2 fix then paged with startIdx = files collected (16, 32, …),
            //    which the cam reads as "after 16": idx 16, 32, 48, … were never
            //    listed — one recording lost at every page boundary (report #43,
            //    "kayıtları eksik gösteriyor"). Seen live on the office Uno
            //    2026-12-09: 34 files counted, page 2 began at idx 17, 33 listed.
            val entries      = mutableListOf<GpFileEntry>()
            val seenIndices  = HashSet<Int>()
            var pages        = 0
            var lastIndex    = 0
            while (entries.size < fileCount) {
                currentCoroutineContext().ensureActive()
                // flag=1 for the first page (startIdx ignored); flag=0 to page the
                // rest, continuing after the last file index received.
                val first = entries.isEmpty()
                val flag: Byte = if (first) 0x01 else 0x00
                val startIdx = if (first) 0 else lastIndex
                sendPacket(GeneralplusProtocol.buildGetNameList(
                    0, type = flag, startIdx = startIdx))
                val listResp = receive(GeneralplusProtocol.CMD_PLAYBACK_GET_LIST)
                if (listResp == null || listResp.data.isEmpty()) {
                    Log.w(TAG, "GetNameList: empty response after idx=$startIdx (have ${entries.size}/$fileCount)")
                    break
                }
                val batch = parseNameList(listResp.data)
                if (batch.isEmpty()) {
                    Log.i(TAG, "GetNameList: no more entries after idx=$startIdx")
                    break
                }
                lastIndex = batch.last().fileIndex
                Log.d(TAG, "GetNameList page ${pages + 1} (flag=$flag, startIdx=$startIdx): " +
                    "${batch.size} entries, idx ${batch.first().fileIndex}..$lastIndex")
                // Guard against firmware that ignores startIdx and re-serves the
                // same page: keep only file indices not yet seen this pass.
                val fresh = batch.filter { seenIndices.add(it.fileIndex) }
                if (fresh.isEmpty()) {
                    Log.w(TAG, "GetNameList: page added no new files — stopping pagination")
                    break
                }
                entries += fresh
                if (++pages > 1024) {    // safety cap ≫ any real SD card; bounds the loop if counts are misreported
                    Log.w(TAG, "GetNameList: pagination cap hit at ${entries.size} entries")
                    break
                }
            }
            if (entries.size == fileCount) {
                Log.i(TAG, "GetNameList: ${entries.size} entries (fileCount=$fileCount, pages=$pages)")
            } else {
                Log.w(TAG, "GetNameList: listed ${entries.size} of $fileCount files (pages=$pages)")
            }
            if (entries.isEmpty()) {
                Log.e(TAG, "GetNameList failed — no entries")
                return@withSession null
            }

            val sorted = sortForDisplay(entries)
            entries.clear()
            entries.addAll(sorted)

            // 4. Build MediaFile objects. Thumbnails are NOT fetched here: one
            //    GetThumbnail round trip per clip kept the whole Media screen on
            //    a spinner until every uncached thumb had arrived — minutes on a
            //    full card, which users read as the app freezing (report #43).
            //    Cached thumbs are used straight away; the rest are returned as
            //    [GpThumbRequest]s for [fetchThumbnails] to fill in afterwards.
            thumbCacheDir.mkdirs()
            val videos = mutableListOf<MediaFile>()
            val photos = mutableListOf<MediaFile>()
            // Videos first: the Videos tab is what opens, so its thumbnails
            // matter before the Photos tab's.
            val missingVideoThumbs = mutableListOf<GpThumbRequest>()
            val missingPhotoThumbs = mutableListOf<GpThumbRequest>()

            val keepThumbNames = mutableSetOf<String>()
            for (entry in entries) {
                val name      = buildFileName(entry)
                // The dashcam recycles fileIndex values when its SD card loops
                // — without the timestamp suffix, today's clip-at-index-N is
                // served from yesterday's cached thumb. Keying by index +
                // recording timestamp guarantees a fresh fetch whenever the
                // recording at a given index changes.
                val thumbName = "gp_thumb_${entry.fileIndex}_" +
                    "%04d%02d%02d_%02d%02d%02d".format(
                        entry.year, entry.month, entry.day,
                        entry.hour, entry.min, entry.sec) + ".jpg"
                val thumbFile = File(thumbCacheDir, thumbName)
                keepThumbNames += thumbName

                val path    = "$GP_PATH_PREFIX${entry.fileIndex}"
                val cached  = thumbFile.exists()
                val isPhoto = entry.typeCode.uppercaseChar() == 'J'
                if (!cached && thumbName !in failedThumbs) {
                    val req = GpThumbRequest(path, name, entry.fileIndex, thumbFile)
                    if (isPhoto) missingPhotoThumbs += req else missingVideoThumbs += req
                }

                val media = MediaFile(
                    path         = path,
                    httpUrl      = RTSP_URL,
                    // Empty until fetchThumbnails caches the JPEG; the card
                    // shows its film/photo placeholder meanwhile.
                    thumbnailUrl = if (cached) Uri.fromFile(thumbFile).toString() else "",
                    name         = name,
                    isPhoto      = isPhoto,
                    dateUnknown  = hasUnknownDate(entry),
                )
                if (isPhoto) photos.add(media) else videos.add(media)
            }

            // Prune cached thumbs that no longer correspond to a current
            // recording on the camera. Without this, the cache grows
            // unboundedly as the SD card loops through filenames.
            thumbCacheDir.listFiles()
                ?.filter { it.name.startsWith("gp_thumb_") && it.name !in keepThumbNames }
                ?.forEach { stale ->
                    if (stale.delete()) Log.d(TAG, "Pruned stale thumb: ${stale.name}")
                }

            val missingThumbs = missingVideoThumbs + missingPhotoThumbs
            Log.i(TAG, "fetchFiles complete: ${videos.size} videos, ${photos.size} photos, " +
                "${missingThumbs.size} thumbnails to fetch")
            val files = GpFetchResult.Files(videos, photos)
            onListed(files)

            // 5. Thumbnails, same session (see the doc comment for why).
            fetchThumbnails(missingThumbs, sendPacket, receive, onThumb)
            files
        }
    }

    /**
     * Thumbnail phase of [fetchFiles], on its already-open session: fetches
     * [requests] in order (videos newest first, then photos, so the grid that's
     * open fills in from the top) and calls [onThumb] as each lands on disk.
     *
     * The cam serves one control session at a time, so this phase is the
     * polite one: before every thumbnail it checks whether a play, download,
     * delete or exit-playback is queued for the session and, if so, stops and
     * hands it over. Thumbnails it didn't reach are fetched by the next
     * listing.
     *
     * A broken clip (the 2–4 s stubs of the SD fault in reports #32/#37, or the
     * clip cut off when the power went) is refused at once and must not hold
     * up the good ones behind it, so a quick NAK is just skipped. Only a slow
     * failure means the cam itself is in trouble: the phase stops after
     * [MAX_THUMB_FAILURES_IN_A_ROW] of those in a row, and at the first clip
     * that doesn't answer at all (the read times out). Same rule as iOS
     * GeneralPlusMediaRepository.loadThumbnails. Thumbnails that fail are not
     * asked for again while this repository lives ([failedThumbs]).
     *
     * Never throws except for cancellation: the list is already on screen, so
     * a failure here must not turn the listing into an error.
     */
    private suspend fun fetchThumbnails(
        requests: List<GpThumbRequest>,
        sendPacket: (ByteArray) -> Unit,
        receive: (Byte) -> GeneralplusProtocol.Response?,
        onThumb: (GpThumbRequest) -> Unit,
    ) {
        if (requests.isEmpty()) return
        var done = 0
        var failuresInARow = 0
        var inFlight: GpThumbRequest? = null
        try {
            for ((i, req) in requests.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (GeneralplusSession.hasWaitingSessions) {
                    Log.i(TAG, "thumbnails: yielding to a queued cam command after $i/${requests.size}")
                    break
                }
                // Camera sends: data chunk(s) + empty ACK end-marker (confirmed PCAP [91][92]).
                // We must drain the empty end-marker so it doesn't pollute the next request.
                inFlight = req
                val startedAt = android.os.SystemClock.elapsedRealtime()
                sendPacket(GeneralplusProtocol.buildPlaybackCmd(
                    0, GeneralplusProtocol.CMD_PLAYBACK_GET_THUMB, req.fileIndex))
                val thumbData = java.io.ByteArrayOutputStream()
                while (true) {
                    val chunk = receive(GeneralplusProtocol.CMD_PLAYBACK_GET_THUMB) ?: break
                    if (chunk.data.isEmpty()) break   // empty ACK = end marker
                    thumbData.write(chunk.data)
                }
                inFlight = null
                if (thumbData.size() == 0) {
                    val tookMs = android.os.SystemClock.elapsedRealtime() - startedAt
                    Log.w(TAG, "GetThumbnail failed for file=${req.fileIndex} (${tookMs} ms)")
                    failedThumbs += req.thumbFile.name
                    if (tookMs > THUMB_SLOW_FAILURE_MS &&
                        ++failuresInARow >= MAX_THUMB_FAILURES_IN_A_ROW) {
                        Log.w(TAG, "thumbnails: $failuresInARow slow failures in a row — stopping")
                        break
                    }
                    continue
                }
                failuresInARow = 0
                // Write via a temp file: the cache treats "file exists" as "thumb
                // complete", so a half-written JPEG must never carry the real name.
                val part = File(req.thumbFile.parentFile, req.thumbFile.name + ".part")
                part.writeBytes(thumbData.toByteArray())
                if (part.renameTo(req.thumbFile)) {
                    done++
                    onThumb(req)
                } else {
                    part.delete()
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val hung = inFlight
            if (hung != null) {
                Log.w(TAG, "GetThumbnail got no answer for file=${hung.fileIndex} " +
                    "(${e.message}) — stopping, not asking for it again")
                failedThumbs += hung.thumbFile.name
            } else {
                Log.w(TAG, "thumbnails: ${e.message}")
            }
        }
        Log.i(TAG, "thumbnails: cached $done/${requests.size}")
    }

    /** A thumbnail [fetchFiles] found missing from the cache. */
    data class GpThumbRequest(
        /** [MediaFile.path] of the clip, `gp://<fileIndex>`. */
        val path: String,
        /** [MediaFile.name]; with [path] it pins the exact recording. */
        val name: String,
        val fileIndex: Int,
        val thumbFile: File,
    ) {
        val thumbnailUrl: String get() = Uri.fromFile(thumbFile).toString()
    }

    /** Outcome of [fetchFiles] when the session itself worked. */
    sealed interface GpFetchResult {
        data class Files(val videos: List<MediaFile>, val photos: List<MediaFile>) : GpFetchResult
        /** GetFileCount was NAKed: the card is empty or unreadable. */
        data object NoReadableFiles : GpFetchResult
    }

    /**
     * Downloads a file via GetRawData streaming and writes it to [destFile].
     * Detects end-of-file from the RIFF header (AVI/MOV) or partial chunk heuristic.
     * [onProgress] is called with 0–100 each time the integer percentage advances.
     * Returns true if at least some data was written successfully.
     */
    suspend fun downloadFile(
        deviceIp: String,
        fileIndex: Int,
        destFile: File,
        onProgress: ((receivedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): Boolean {
        Log.i(TAG, "downloadFile: fileIndex=$fileIndex → ${destFile.name}")

        val success = GeneralplusSession.withSession { _, sendPacket, receive ->
            // Switch to Playback mode
            sendPacket(GeneralplusProtocol.buildSetMode(0, GeneralplusProtocol.DEVICE_MODE_PLAYBACK))
            receive(GeneralplusProtocol.CMD_SET_MODE)

            // Stop any active RTSP stream before GetRawData (confirmed from PCAP [97→98→99])
            sendPacket(GeneralplusProtocol.buildPlaybackStop(0))
            receive(GeneralplusProtocol.CMD_PLAYBACK_STOP)

            // Start streaming the raw file data
            sendPacket(GeneralplusProtocol.buildPlaybackCmd(
                0, GeneralplusProtocol.CMD_PLAYBACK_GET_RAW, fileIndex))

            var totalExpected      = Long.MAX_VALUE
            var totalReceived      = 0L
            var firstChunk        = true
            var lastReportedPct   = -1

            FileOutputStream(destFile).use { out ->
                while (totalReceived < totalExpected) {
                    currentCoroutineContext().ensureActive()
                    val chunk = receive(GeneralplusProtocol.CMD_PLAYBACK_GET_RAW) ?: break
                    out.write(chunk.data)
                    totalReceived += chunk.data.size

                    // Parse RIFF file size from the first chunk header
                    if (firstChunk) {
                        firstChunk = false
                        if (chunk.data.size >= 8 &&
                            chunk.data[0] == 0x52.toByte() && chunk.data[1] == 0x49.toByte() &&
                            chunk.data[2] == 0x46.toByte() && chunk.data[3] == 0x46.toByte()) {
                            // RIFF: bytes 4-7 = data size (LE uint32). Total = data size + 8.
                            val riffDataSize = ByteBuffer.wrap(chunk.data, 4, 4)
                                .order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                            totalExpected = riffDataSize + 8
                            Log.d(TAG, "RIFF detected: totalExpected=$totalExpected bytes")
                        }
                    }

                    // Emit progress only when the integer percentage advances (max 100 callbacks).
                    if (totalExpected != Long.MAX_VALUE) {
                        val pct = ((totalReceived * 100L) / totalExpected).toInt().coerceIn(0, 100)
                        if (pct != lastReportedPct) {
                            lastReportedPct = pct
                            onProgress?.invoke(totalReceived, totalExpected)
                        }
                    }

                    Log.v(TAG, "Chunk: ${chunk.data.size} B, total=$totalReceived / $totalExpected")

                    // Partial chunk = EOF fallback only when no RIFF size is known.
                    // PCAP shows the first real chunk can be 61390 B (not 61440) and 50-byte
                    // packets appear mid-stream, so this heuristic is only safe as a last resort.
                    if (totalExpected == Long.MAX_VALUE &&
                        chunk.data.size < GeneralplusProtocol.RAW_DATA_CHUNK_SIZE) break
                }
            }

            val ok = totalReceived > 0
            if (ok) Log.i(TAG, "downloadFile: done — $totalReceived bytes")
            else    Log.e(TAG, "downloadFile: no data received")
            ok
        }
        return success == true
    }

    /**
     * Deletes a file from the camera's SD card.
     * Returns true on ACK from camera; false on NAK or session failure.
     */
    suspend fun deleteFile(deviceIp: String, fileIndex: Int): Boolean {
        Log.i(TAG, "deleteFile: fileIndex=$fileIndex")

        val success = GeneralplusSession.withSession { _, sendPacket, receive ->
            sendPacket(GeneralplusProtocol.buildSetMode(0, GeneralplusProtocol.DEVICE_MODE_PLAYBACK))
            receive(GeneralplusProtocol.CMD_SET_MODE)

            // Stop any active stream so the file is not locked (PCAP [154] NAK when streaming)
            sendPacket(GeneralplusProtocol.buildPlaybackStop(0))
            receive(GeneralplusProtocol.CMD_PLAYBACK_STOP)

            sendPacket(GeneralplusProtocol.buildPlaybackCmd(
                0, GeneralplusProtocol.CMD_PLAYBACK_DELETE, fileIndex))
            val ack = receive(GeneralplusProtocol.CMD_PLAYBACK_DELETE)
            val ok  = ack != null
            if (ok) Log.i(TAG, "deleteFile: ACK — success")
            else    Log.w(TAG, "deleteFile: NAK or no ACK")
            ok
        }
        return success == true
    }

    /**
     * Prepares the camera for RTSP playback of a specific file.
     *
     * Sequence confirmed from PCAP (PCAPdroid_01_Nis_21_54_57.pcap):
     *   1. SetMode(PLAYBACK) — ensure the camera is in playback mode (new session)
     *   2. RestartStreaming   — reinitialise the camera's RTSP server for file playback
     *   3. StartPlayback(fileIndex) — direct the stream to the requested file
     *
     * IMPORTANT: No Stop(0x41) before RestartStreaming — the PCAP shows the Viidure app
     * does NOT send Stop before playback. Sending Stop causes RestartStreaming to NAK.
     *
     * The GPSOCKET TCP session is held open (not closed) because the camera stops
     * the RTSP stream when the control connection drops.  [exitPlayback] releases it.
     *
     * Returns true if commands were sent (caller should then open [RTSP_URL]).
     */
    suspend fun preparePlayback(deviceIp: String, fileIndex: Int): Boolean {
        Log.i(TAG, "preparePlayback: fileIndex=$fileIndex")

        val success = GeneralplusSession.withSession(holdOpen = true) { send, sendPacket, receive ->
            // 0. The camera plays the clip through its own speaker too; the
            //    phone plays it now (report #46), so mute the camera meanwhile.
            speakerMute?.mute(sendPacket, receive)

            // 1. Ensure camera is in Playback mode (new TCP session; mode may not persist)
            sendPacket(GeneralplusProtocol.buildSetMode(0, GeneralplusProtocol.DEVICE_MODE_PLAYBACK))
            receive(GeneralplusProtocol.CMD_SET_MODE)

            // 2. Restart the streaming server (switches RTSP from live to file playback)
            send(GeneralplusProtocol.MODE_GENERAL, GeneralplusProtocol.CMD_RESTART_STREAMING)
            receive(GeneralplusProtocol.CMD_RESTART_STREAMING)

            // 3. Start streaming the requested file
            sendPacket(GeneralplusProtocol.buildPlaybackCmd(
                0, GeneralplusProtocol.CMD_PLAYBACK_START, fileIndex))
            val ack = receive(GeneralplusProtocol.CMD_PLAYBACK_START)
            if (ack == null) Log.w(TAG, "preparePlayback: no ACK — camera may already be streaming")
            else             Log.i(TAG, "preparePlayback: ACK — camera streaming file $fileIndex")
            true  // treat as success regardless of ACK
        }
        return success == true
    }

    /**
     * Restores the camera to recording mode after leaving the Media screen.
     *
     * Uses the held playback session if available (i.e. the user played a file),
     * otherwise opens a fresh session. Always releases the held session at the end.
     *
     * Full sequence confirmed from PCAP [164-179] and GoplusPlayerActivity.java:
     *   1. Stop(0x41)                  — stop any active RTSP file stream
     *   2. SetMode(DEVICE_MODE_RECORD) — switch device back to record mode
     *   3. MODE_RECORD cmd=0x00        — explicitly start recording (PCAP [172])
     *   4. RestartStreaming             — restart the live RTSP stream
     */
    suspend fun exitPlayback(deviceIp: String) {
        Log.i(TAG, "exitPlayback")

        // Use the held playback session if available; otherwise open a fresh one.
        val ran = GeneralplusSession.onHeldSession { send, sendPacket, receive ->
            sendExitCommands(send, sendPacket, receive)
        }
        if (ran == null) {
            GeneralplusSession.withSession { send, sendPacket, receive ->
                sendExitCommands(send, sendPacket, receive)
            }
        }
        GeneralplusSession.releaseHeldSession()
    }

    private fun sendExitCommands(
        send: (Byte, Byte) -> Unit,
        sendPacket: (ByteArray) -> Unit,
        receive: (Byte) -> GeneralplusProtocol.Response?,
    ) {
        // 1. Stop active RTSP stream
        sendPacket(GeneralplusProtocol.buildPlaybackStop(0))
        receive(GeneralplusProtocol.CMD_PLAYBACK_STOP)

        // Give the camera its speaker back now the clip has stopped.
        speakerMute?.restore(sendPacket, receive)

        // 2. Switch to Record device mode
        sendPacket(GeneralplusProtocol.buildSetMode(0, GeneralplusProtocol.DEVICE_MODE_RECORD))
        receive(GeneralplusProtocol.CMD_SET_MODE)

        // 3. Start recording (MODE_RECORD=0x01, cmd=0x00 — 12-byte basic command)
        send(GeneralplusProtocol.MODE_RECORD, 0x00)
        receive(0x00)

        // 4. Restart live RTSP stream
        send(GeneralplusProtocol.MODE_GENERAL, GeneralplusProtocol.CMD_RESTART_STREAMING)
        receive(GeneralplusProtocol.CMD_RESTART_STREAMING)
    }

    // ── Private helpers ────────────────────────────────────────────────────────

    /** Parsed entry from a GetNameList response. */
    data class GpFileEntry(
        val typeCode: Char,
        val fileIndex: Int,
        val year: Int, val month: Int, val day: Int,
        val hour: Int, val min: Int, val sec: Int,
    )

    /**
     * Parses the binary GetNameList response payload.
     * Format: count(1B) + entries(13B each).
     */
    private fun parseNameList(data: ByteArray): List<GpFileEntry> {
        if (data.isEmpty()) return emptyList()
        val count   = data[0].toInt() and 0xFF
        val entries = mutableListOf<GpFileEntry>()
        var offset  = 1
        repeat(count) {
            if (offset + 13 > data.size) return@repeat
            val entry = GpFileEntry(
                typeCode  = (data[offset].toInt() and 0xFF).toChar(),
                fileIndex = ByteBuffer.wrap(data, offset + 1, 2)
                    .order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF,
                year      = (data[offset + 3].toInt() and 0xFF) + 2000,
                month     = data[offset + 4].toInt() and 0xFF,
                day       = data[offset + 5].toInt() and 0xFF,
                hour      = data[offset + 6].toInt() and 0xFF,
                min       = data[offset + 7].toInt() and 0xFF,
                sec       = data[offset + 8].toInt() and 0xFF,
            )
            entries.add(entry)
            Log.d(TAG, "  entry: type=${entry.typeCode} idx=${entry.fileIndex} " +
                "${entry.year}-${entry.month.toString().padStart(2,'0')}-${entry.day.toString().padStart(2,'0')} " +
                "${entry.hour.toString().padStart(2,'0')}:${entry.min.toString().padStart(2,'0')}:${entry.sec.toString().padStart(2,'0')}")
            offset += 13
        }
        return entries
    }
}
