package tr.trafy.kamera.data.report

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Local record of the reports this install delivered, so the app can later
 * tell the user "the problem you reported was fixed" (server contract:
 * docs/mobile-reports-api.md, "Rapor durumu").
 *
 * Independent of the upload queue, which deletes a report once the server
 * accepts it. Only user feedback is tracked; crash reports are not. At most
 * [MAX_RECORDS] records are kept, none older than [MAX_AGE_MS]. The store is
 * one small JSON file, written atomically.
 */
object ReportTracker {

    private const val TAG = "Trafy.ReportTracker"
    private const val FILE_NAME = "report_tracker.json"
    private const val MAX_RECORDS = 50
    private const val MAX_AGE_MS = 180L * 24 * 60 * 60 * 1000

    data class Record(
        val id: String,
        val type: String,
        val title: String,
        val sentAt: Long,
        /** Server `publicStatus`: received | in_progress | resolved | wont_fix. */
        val status: String = "received",
        val duplicate: Boolean = false,
        val message: String? = null,
        val fixedInVersion: String? = null,
        /** Server `fixAvailable`: is the fixing version live in the store? null = unknown. */
        val fixAvailable: Boolean? = null,
        /** Server `updatedAt` (ISO-8601 UTC, compares as a string). */
        val updatedAt: String = "",
        /** `updatedAt` of the news the user has opened. */
        val seenUpdatedAt: String = "",
        /** `updatedAt` we already raised a bell or notification for. */
        val notifiedUpdatedAt: String = "",
        /** False while the server hasn't confirmed the latest `seen`. */
        val seenSynced: Boolean = true,
    ) {
        /** A message to show, or a resolution, the user hasn't opened yet. */
        val hasNews: Boolean
            get() = updatedAt > seenUpdatedAt && (message != null || status == "resolved")

        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("type", type).put("title", title).put("sentAt", sentAt)
            .put("status", status).put("duplicate", duplicate)
            .put("message", message ?: JSONObject.NULL)
            .put("fixedInVersion", fixedInVersion ?: JSONObject.NULL)
            .put("fixAvailable", fixAvailable ?: JSONObject.NULL)
            .put("updatedAt", updatedAt).put("seenUpdatedAt", seenUpdatedAt)
            .put("notifiedUpdatedAt", notifiedUpdatedAt).put("seenSynced", seenSynced)

        companion object {
            fun fromJson(o: JSONObject) = Record(
                id = o.getString("id"),
                type = o.optString("type", "other"),
                title = o.optString("title", ""),
                sentAt = o.optLong("sentAt", 0L),
                status = o.optString("status", "received"),
                duplicate = o.optBoolean("duplicate", false),
                message = o.optString("message").takeIf { !o.isNull("message") && it.isNotBlank() },
                fixedInVersion = o.optString("fixedInVersion").takeIf { !o.isNull("fixedInVersion") && it.isNotBlank() },
                fixAvailable = if (o.has("fixAvailable") && !o.isNull("fixAvailable")) o.optBoolean("fixAvailable") else null,
                updatedAt = o.optString("updatedAt", ""),
                seenUpdatedAt = o.optString("seenUpdatedAt", ""),
                notifiedUpdatedAt = o.optString("notifiedUpdatedAt", ""),
                seenSynced = o.optBoolean("seenSynced", true),
            )
        }
    }

    private val lock = Any()
    private val _records = MutableStateFlow<List<Record>>(emptyList())
    /** Newest first. Loaded lazily by [load]. */
    val records: StateFlow<List<Record>> = _records.asStateFlow()
    @Volatile private var loaded = false
    @Volatile private var lastCheckedAt = 0L

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE_NAME)

    /** Tests only: forget the in-memory copy so the next [load] reads the file again. */
    internal fun resetForTest() = synchronized(lock) {
        loaded = false
        lastCheckedAt = 0L
        _records.value = emptyList()
    }

    fun load(context: Context): List<Record> = synchronized(lock) {
        if (!loaded) {
            val f = file(context)
            val (recs, checked) = runCatching {
                val root = JSONObject(f.readText())
                val arr = root.optJSONArray("records") ?: JSONArray()
                (0 until arr.length()).mapNotNull { runCatching { Record.fromJson(arr.getJSONObject(it)) }.getOrNull() } to
                    root.optLong("lastCheckedAt", 0L)
            }.getOrElse { emptyList<Record>() to 0L }
            _records.value = prune(recs)
            lastCheckedAt = checked
            loaded = true
        }
        _records.value
    }

    fun lastCheckedAt(context: Context): Long { load(context); return lastCheckedAt }

    /** Called when the server answers 2xx for a report (direct send or queue flush). */
    fun recordDelivered(context: Context, payload: JSONObject) {
        val type = payload.optString("reportType")
        if (type == "crash" || type.isBlank()) return
        val id = payload.optString("clientReportId").takeIf { it.isNotBlank() } ?: return
        val title = payload.optString("description").replace(Regex("\\s+"), " ").trim().take(80)
        update(context) { list ->
            if (list.any { it.id == id }) list
            else listOf(Record(id = id, type = type, title = title, sentAt = System.currentTimeMillis())) + list
        }
        Log.i(TAG, "tracking report $id ($type)")
    }

    /** Merges `/reports/status` rows into the store. Returns the merged list. */
    fun applyServerStatus(context: Context, rows: List<JSONObject>, checkedAt: Long): List<Record> {
        val byId = rows.associateBy { it.optString("id") }
        return update(context, checkedAt) { list ->
            list.map { r ->
                val o = byId[r.id] ?: return@map r
                r.copy(
                    status = o.optString("publicStatus", r.status),
                    duplicate = o.optBoolean("duplicate", false),
                    message = o.optString("message").takeIf { !o.isNull("message") && it.isNotBlank() },
                    fixedInVersion = o.optString("fixedInVersion").takeIf { !o.isNull("fixedInVersion") && it.isNotBlank() },
                    fixAvailable = if (o.has("fixAvailable") && !o.isNull("fixAvailable")) o.optBoolean("fixAvailable") else null,
                    updatedAt = o.optString("updatedAt", r.updatedAt),
                )
            }
        }
    }

    /** The user opened the news for [ids]: mark it read locally (server sync follows). */
    fun markSeen(context: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        update(context) { list ->
            list.map { r -> if (r.id in ids && r.updatedAt > r.seenUpdatedAt) r.copy(seenUpdatedAt = r.updatedAt, seenSynced = false) else r }
        }
    }

    fun markSeenSynced(context: Context, ids: Collection<String>) {
        update(context) { list -> list.map { r -> if (r.id in ids) r.copy(seenSynced = true) else r } }
    }

    fun markNotified(context: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        update(context) { list -> list.map { r -> if (r.id in ids) r.copy(notifiedUpdatedAt = r.updatedAt) else r } }
    }

    private fun prune(list: List<Record>): List<Record> {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        return list.filter { it.sentAt >= cutoff }.sortedByDescending { it.sentAt }.take(MAX_RECORDS)
    }

    private fun update(context: Context, checkedAt: Long? = null, transform: (List<Record>) -> List<Record>): List<Record> =
        synchronized(lock) {
            load(context)
            val next = prune(transform(_records.value))
            if (checkedAt != null) lastCheckedAt = checkedAt
            if (writeAtomic(file(context), next, lastCheckedAt)) _records.value = next
            _records.value
        }

    private fun writeAtomic(target: File, list: List<Record>, checkedAt: Long): Boolean = runCatching {
        val json = JSONObject()
            .put("lastCheckedAt", checkedAt)
            .put("records", JSONArray().apply { list.forEach { put(it.toJson()) } })
            .toString()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(json)
        if (!tmp.renameTo(target)) { tmp.delete(); error("rename failed") }
        true
    }.getOrElse {
        Log.w(TAG, "write failed: ${it.message}")
        false
    }
}
