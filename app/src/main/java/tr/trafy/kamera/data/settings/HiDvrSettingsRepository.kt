package tr.trafy.kamera.data.settings

import android.content.Context
import android.util.Log
import android.util.Xml
import tr.trafy.kamera.data.media.HiDvrMediaRepository
import tr.trafy.kamera.data.media.HiDvrRecordingWatch
import tr.trafy.kamera.data.model.SettingItem
import tr.trafy.kamera.data.model.SettingOption
import tr.trafy.kamera.data.network.DashcamHttpClient
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/**
 * Fetches and applies dashcam settings for HiSilicon (HiDVR) devices.
 *
 * Flow:
 *  1. GET /app/bin/cammenu.xml  → parse XML → list of items with options
 *  2. For each item, GET current value via getcamparam.cgi / getcommparam.cgi
 *  3. To apply a change:
 *       stop recording → setcamparam.cgi or setcommparam.cgi → start recording
 *
 * Reference: HiDvrProtocol.java, HiCapabilityManager.java
 */
class HiDvrSettingsRepository(private val context: Context) {

    companion object {
        private const val TAG     = "Trafy.SettingsRepo"
        private const val CGI     = "/cgi-bin/hisnet"
        private const val WORKMODE = "NORM_REC"

        /** Settings key of the "Format SD Card" row (a key, not a CGI name). */
        const val KEY_FORMAT = "format"

        /**
         * The firmware wants 8 s between `workmodecmd stop` and the format
         * command (GoLook HiDvrProtocol.formatSdCard; PROTOCOL_REFERENCE §1.7).
         */
        private const val FORMAT_AFTER_STOP_MS = 8_000L

        /**
         * Keys that use the "cam" CGI path (requires &-workmode=).
         * All other keys use the "comm" CGI path.
         * Source: HiDvrProtocol.java getParamType()
         */
        private val CAM_TYPE_KEYS = setOf(
            "MIRROR", "WATERMARKID", "MD_SENSITIVITY", "ENC_PAYLOAD_TYPE",
            "FLIP", "Rec_Split_Time", "MEDIAMODE", "ENABLEWATERMARK"
        )

        /**
         * Fallback menu used when the camera does not serve cammenu.xml.
         * Applies to "old HiSilicon" firmware variants (e.g. Trafy Dos / HiCV610)
         * whose SDK exposes capability CGIs per key but no aggregate menu XML.
         * Source: HiCapabilityManager.getDefultCapabilityList() in the reference app.
         */
        private val DEFAULT_DROPDOWN_KEYS = listOf(
            "MEDIAMODE", "ENC_PAYLOAD_TYPE", "AUDIO", "Rec_Split_Time",
            "GSR_SENSITIVITY", "GSR_PARKING", "LOW_FPS_REC", "LOW_FPS_REC_TIME",
            "LOW_POWER_PROTECT", "VOLUME", "FLIP", "MIRROR",
        )

        /**
         * Keys we hide from the UI even if the camera advertises them.
         * `ANTIFLICKER` is rejected by the firmware (writes are no-ops) and the OEM
         * GoLook app never shows it — keeping it would surface a dead control.
         */
        private val EXCLUDED_KEYS = setOf("ANTIFLICKER")

        /** Always-present action items for old-HiSilicon devices. */
        private val DEFAULT_ACTION_KEYS = listOf(
            "getwifi.cgi?",   // Wi-Fi dialog (intercepted in SettingsScreen)
            KEY_FORMAT,       // Destructive: format SD card (formatSdCard)
            "reset.cgi?",     // Destructive: factory reset
        )

        /**
         * Fallback values for keys whose capability CGI may be missing on old
         * HiSilicon firmware. Source: HiDvrProtocol.getCapability().
         *
         * Used ONLY when the cam's own capability CGI returns nothing. The
         * Trafy Dos (boardversion "Hi.C610BD…", GoLook's "new Hi" family)
         * answers the capability CGI with string values — LOW_POWER_PROTECT
         * = "11.8V,12.0V,12.2V", LOW_FPS_REC = "OFF,15MIN,12H,24H,48H" — and
         * rejects the numeric ids below with SvrFuncResult="-2222". It has no
         * LOW_FPS_REC_TIME key at all (duration is folded into LOW_FPS_REC).
         */
        private val HARDCODED_CAPABILITY = mapOf(
            "AUDIO"             to "0,1",
            "LOW_FPS_REC"       to "0,1",
            "LOW_FPS_REC_TIME"  to "0,1,2,3",
            "LOW_POWER_PROTECT" to "0,1,2",
        )
    }

    // ── Public API ─────────────────────────────────────────────────────────

    /**
     * Fetches the full settings list from the camera, including current values.
     * Returns null if the camera is unreachable or the XML is unparseable.
     */
    suspend fun fetchAll(deviceIp: String): List<SettingItem>? {
        Log.i(TAG, "fetchAll deviceIp=$deviceIp")

        val xmlBody = DashcamHttpClient.get("http://$deviceIp/app/bin/cammenu.xml")
        val skeletons: List<SettingItem> = if (xmlBody != null) {
            Log.d(TAG, "cammenu.xml received (${xmlBody.length} bytes)")
            val parsed = parseMenuXml(xmlBody).filter { it.key !in EXCLUDED_KEYS }
            Log.i(TAG, "Parsed ${parsed.size} menu items from XML")
            parsed
        } else {
            Log.w(TAG, "cammenu.xml not available — falling back to default capability list")
            emptyList()
        }

        // Old-HiSilicon fallback: no cammenu.xml, probe each default key's capability CGI.
        val items = if (skeletons.isEmpty()) fetchDefaultItems(deviceIp) else skeletons
        if (items.isEmpty()) {
            Log.e(TAG, "No menu items — neither cammenu.xml nor capability CGIs returned data")
            return null
        }

        // Fetch current values in parallel for speed
        return coroutineScope {
            items.map { item ->
                async { item.withCurrentValue(deviceIp) }
            }.awaitAll()
        }
    }

    /**
     * Builds the settings list for old-HiSilicon firmware that doesn't serve
     * cammenu.xml (e.g. Trafy Dos / HiCV610_*).
     *
     * For each dropdown key, probes getcamparamcapability.cgi / getcommparamcapability.cgi
     * to discover valid option values; items whose capability fetch returns empty are
     * dropped so the UI never renders un-configurable rows. Action items (Format, Reset,
     * Wi-Fi) are always included.
     */
    private suspend fun fetchDefaultItems(deviceIp: String): List<SettingItem> = coroutineScope {
        val base = "http://$deviceIp$CGI"

        val dropdowns = DEFAULT_DROPDOWN_KEYS.map { key ->
            async {
                // The cam's own list wins: its values are what setcommparam accepts.
                val capUrl = if (isCamType(key)) {
                    "$base/getcamparamcapability.cgi?&-workmode=$WORKMODE&-type=$key"
                } else {
                    "$base/getcommparamcapability.cgi?&-type=$key"
                }
                val camCapability = DashcamHttpClient.get(capUrl)
                    ?.let { parseVarValue(it, "capability") }
                    ?.takeIf { it.isNotEmpty() }
                val raw = camCapability ?: HARDCODED_CAPABILITY[key]?.takeIf {
                    // Only fall back when the key exists on this firmware —
                    // otherwise we'd render a row whose every write fails.
                    isKeySupported(base, key)
                }
                if (raw.isNullOrEmpty()) {
                    Log.v(TAG, "  $key → capability empty, skipping")
                    null
                } else {
                    val options = raw.split(",")
                        .filter { it.isNotEmpty() }
                        .map { value -> SettingOption(value, HiDvrTranslations.optionLabel(context, key, value, value)) }
                    if (options.size < 2) {
                        // Cam exposes only one value — no choice to offer the user. Hide.
                        // E.g. Trafy Dos firmware reports MEDIAMODE="1080P_1080P" and
                        // ENC_PAYLOAD_TYPE="H264" only; rendering a picker with a
                        // single option is dead UX.
                        Log.v(TAG, "  $key → only ${options.size} option(s), skipping")
                        null
                    } else {
                        SettingItem(
                            key               = key,
                            title             = HiDvrTranslations.title(context, key, key),
                            currentValue      = "",
                            currentValueLabel = "",
                            options           = options,
                            description       = HiDvrTranslations.description(context, key),
                        )
                    }
                }
            }
        }.awaitAll().filterNotNull()

        val actions = DEFAULT_ACTION_KEYS.map { key ->
            SettingItem(
                key               = key,
                title             = HiDvrTranslations.title(context, key, key),
                currentValue      = "",
                currentValueLabel = "",
                options           = emptyList(),
                description       = HiDvrTranslations.description(context, key),
            )
        }

        Log.i(TAG, "fetchDefaultItems: ${dropdowns.size} dropdowns + ${actions.size} actions = ${dropdowns.size + actions.size} items")
        dropdowns + actions
    }

    /**
     * Stops recording, applies one setting, then resumes recording.
     * Returns true if the CGI set call succeeded (HTTP 200).
     */
    suspend fun applySetting(deviceIp: String, key: String, value: String): Boolean {
        Log.i(TAG, "applySetting key=$key value=$value")
        val base = "http://$deviceIp$CGI"

        // Stop recording so the camera accepts the parameter change
        HiDvrRecordingWatch.notePaused()
        val stopped = DashcamHttpClient.probe("$base/workmodecmd.cgi?&-cmd=stop")
        Log.d(TAG, "Stop recording → $stopped")

        val setUrl = if (isCamType(key)) {
            "$base/setcamparam.cgi?&-workmode=$WORKMODE&-type=$key&-value=$value"
        } else {
            "$base/setcommparam.cgi?&-type=$key&-value=$value"
        }
        // Some HiSilicon firmware returns HTTP 200 with a negative SvrFuncResult when
        // the device logically rejects the request (unsupported value, wrong mode, etc).
        // probe() would treat that as success; inspect the body to catch the rejection.
        val body = DashcamHttpClient.get(setUrl)
        val success = body != null && !isCgiFailure(body)
        Log.i(TAG, "Set $key=$value → success=$success (body=${body?.take(80)})")

        // Always resume recording afterwards. A refusal over the card shows on
        // Home (report #47).
        val started = HiDvrMediaRepository().startRecording(deviceIp)
        Log.d(TAG, "Start recording → $started")

        return success
    }

    /**
     * Detects HiSilicon CGI logical-error responses. Example body:
     *   SvrFuncResult="-2222"
     *   SvrFuncResult="-1"
     * A negative result on any `SvrFuncResult` line signals device rejection.
     */
    private fun isCgiFailure(body: String): Boolean {
        val marker = "SvrFuncResult=\""
        var idx = body.indexOf(marker)
        while (idx >= 0) {
            val start = idx + marker.length
            val end = body.indexOf('"', start)
            if (end < 0) break
            if (body.substring(start, end).startsWith("-")) return true
            idx = body.indexOf(marker, end)
        }
        return false
    }

    // ── Private helpers ────────────────────────────────────────────────────

    private fun isCamType(key: String) = key in CAM_TYPE_KEYS

    /** True when the cam answers a current value for [key] (unknown keys get SvrFuncResult="-2222"). */
    private suspend fun isKeySupported(base: String, key: String): Boolean {
        val url = if (isCamType(key)) {
            "$base/getcamparam.cgi?&-workmode=$WORKMODE&-type=$key"
        } else {
            "$base/getcommparam.cgi?&-type=$key"
        }
        val supported = DashcamHttpClient.get(url)?.let { parseVarValue(it, "value") } != null
        if (!supported) Log.v(TAG, "  $key → not supported by this firmware, skipping")
        return supported
    }

    enum class FormatResult { OK, REJECTED, NO_RESPONSE }

    /**
     * Formats the SD card the way GoLook does (HiDvrProtocol.formatSdCard):
     * stop recording, wait 8 s, send `sdcommand.cgi?&-format`, then resume
     * recording.
     *
     * Report #39: the "format" row used to go through [executeAction], which
     * turned the key into `format.cgi?`. The firmware has no such CGI, so
     * "SD Kartı Formatla" never formatted the card on a HiSilicon cam.
     */
    suspend fun formatSdCard(deviceIp: String): FormatResult {
        val base = "http://$deviceIp$CGI"
        HiDvrRecordingWatch.notePaused()
        val stopped = DashcamHttpClient.probe("$base/workmodecmd.cgi?&-cmd=stop")
        Log.i(TAG, "formatSdCard: stop recording → $stopped, waiting ${FORMAT_AFTER_STOP_MS / 1000} s")
        delay(FORMAT_AFTER_STOP_MS)
        val body = DashcamHttpClient.get("$base/sdcommand.cgi?&-format")
        val result = when {
            body == null        -> FormatResult.NO_RESPONSE
            isCgiFailure(body)  -> FormatResult.REJECTED
            else                -> FormatResult.OK
        }
        Log.i(TAG, "formatSdCard → $result (body=${body?.replace('\n', ' ')?.take(80)})")
        // A fresh card may still be mounting: the watch check that follows a
        // format retries, so this start doesn't raise the card notice itself.
        val started = HiDvrMediaRepository().start(deviceIp)
        Log.i(TAG, "formatSdCard: start recording → $started")
        return result
    }

    /**
     * Executes an action-type item (Factory Reset, About, etc.). The format
     * row has its own sequence: [formatSdCard].
     * Returns the raw CGI response body, or null on network failure.
     */
    suspend fun executeAction(deviceIp: String, key: String): String? {
        val base = "http://$deviceIp$CGI"
        val cgiName = if (key.endsWith(".cgi?")) key else "$key.cgi?"
        val url = "$base/$cgiName"
        Log.i(TAG, "executeAction: $url")
        return DashcamHttpClient.get(url)
    }

    /**
     * Fetches current WiFi SSID and password from the camera.
     * The response is a JS-style variable block: var ssid="..."; var password="...";
     */
    suspend fun getWifiSettings(deviceIp: String): WifiSettings? {
        val body = DashcamHttpClient.get("http://$deviceIp$CGI/getwifi.cgi?") ?: return null
        // Newer HiSilicon firmware exposes `var ssid="…"`; old variants (Trafy Dos /
        // HiCV610) expose `var wifissid="…"` and omit password entirely.
        val ssid = parseVarValue(body, "ssid")
            ?: parseVarValue(body, "wifissid")
            ?: return null
        val password = parseVarValue(body, "password") ?: ""
        Log.i(TAG, "getWifiSettings: ssid=$ssid password=${if (password.isEmpty()) "<not returned>" else "***"}")
        return WifiSettings(ssid, password)
    }

    /**
     * Sets a new WiFi password on the camera (keeps existing SSID).
     * Tries the newer `setwifissid.cgi` endpoint first; falls back to the old
     * HiSilicon `setwifi.cgi` form for firmware that rejects the newer path.
     */
    suspend fun setWifiPassword(deviceIp: String, ssid: String, newPassword: String): Boolean {
        val base = "http://$deviceIp$CGI"
        Log.i(TAG, "setWifiPassword: ssid=$ssid")
        if (DashcamHttpClient.probe("$base/setwifissid.cgi?&-ssid=$ssid&-password=$newPassword")) {
            return true
        }
        Log.w(TAG, "setwifissid.cgi failed — trying old-HiSilicon setwifi.cgi")
        return DashcamHttpClient.probe("$base/setwifi.cgi?&-wifissid=$ssid&-wifikey=$newPassword")
    }

    data class WifiSettings(val ssid: String, val password: String)

    /**
     * Fetches the current value for this item and returns a copy with it filled in.
     * Action items (empty options) skip the CGI fetch.
     */
    private suspend fun SettingItem.withCurrentValue(deviceIp: String): SettingItem {
        if (options.isEmpty()) return this   // action-type: no value to fetch
        val base = "http://$deviceIp$CGI"
        val url = if (isCamType(key)) {
            "$base/getcamparam.cgi?&-workmode=$WORKMODE&-type=$key"
        } else {
            "$base/getcommparam.cgi?&-type=$key"
        }
        val body = DashcamHttpClient.get(url)
        val rawValue = body?.let { parseVarValue(it, "value") } ?: ""
        // If the picker options (built from cammenu.xml) don't include the
        // cam's current value — e.g. SPEECH=2 (Çince) on G3518 firmware that
        // only advertises 0/1 in its menu — fall back to the translations
        // table so the row shows "Çince" instead of bare "2".
        val label = options.find { it.value == rawValue }?.label
            ?: HiDvrTranslations.optionLabel(context, key, rawValue, rawValue)
        Log.v(TAG, "  $key → value='$rawValue' label='$label'")
        return copy(currentValue = rawValue, currentValueLabel = label)
    }

    /**
     * Parses the XML served by the camera at /app/bin/cammenu.xml.
     *
     * Expected structure:
     *   <camera>
     *     <menu id="MEDIAMODE" title="Video Resolution">
     *       <item id="1080P30" content="1080P 30fps"/>
     *       <item id="720P60"  content="720P 60fps"/>
     *     </menu>
     *     <menu id="AUDIO" title="Audio">
     *       <item id="0" content="Off"/>
     *       <item id="1" content="On"/>
     *     </menu>
     *   </camera>
     *
     * Items with no <item> children are action-type (Format SD, etc.) and are skipped.
     */
    private fun parseMenuXml(xml: String): List<SettingItem> {
        val result = mutableListOf<SettingItem>()
        try {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(xml))

            var menuKey   = ""
            var menuTitle = ""
            val menuOptions = mutableListOf<SettingOption>()
            var insideMenu  = false

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "menu" -> {
                            val rawId    = parser.getAttributeValue(null, "id")    ?: ""
                            val rawTitle = parser.getAttributeValue(null, "title") ?: rawId
                            menuKey     = rawId
                            menuTitle   = HiDvrTranslations.title(context, rawId, rawTitle)
                            menuOptions.clear()
                            insideMenu  = true
                        }
                        "item" -> if (insideMenu) {
                            val id      = parser.getAttributeValue(null, "id")      ?: ""
                            val content = parser.getAttributeValue(null, "content") ?: id
                            if (id.isNotEmpty()) {
                                val label = HiDvrTranslations.optionLabel(context, menuKey, id, content)
                                menuOptions.add(SettingOption(id, label))
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> if (parser.name == "menu" && insideMenu) {
                        insideMenu = false
                        if (menuKey.isNotEmpty()) {
                            // SPEECH: G3518 export firmware advertises only 0/1 in
                            // its menu, but the underlying firmware also accepts 2
                            // (Chinese voice commands) — surface it so users whose
                            // cam is currently set to 2 can switch back to it after
                            // testing other options.
                            if (menuKey == "SPEECH" && menuOptions.none { it.value == "2" }) {
                                menuOptions.add(SettingOption(
                                    "2",
                                    HiDvrTranslations.optionLabel(context, menuKey, "2", "2"),
                                ))
                            }
                            // Hide picker rows the firmware doesn't actually let
                            // the user change. Action items (Format, Reset, Wi-Fi)
                            // legitimately have zero <item> children — keep those.
                            // We only drop pickers whose option list collapsed to
                            // exactly one entry (no real choice for the user).
                            if (menuOptions.size == 1) {
                                Log.v(TAG, "parseMenuXml: $menuKey has only one option, skipping")
                            } else {
                                result.add(SettingItem(
                                    key              = menuKey,
                                    title            = menuTitle,
                                    currentValue     = "",
                                    currentValueLabel = "",
                                    options          = menuOptions.toList(),
                                    description      = HiDvrTranslations.description(context, menuKey),
                                ))
                            }
                        }
                    }
                }
                event = parser.next()
            }
        } catch (e: Exception) {
            Log.e(TAG, "XML parse error: ${e.message}")
        }
        Log.d(TAG, "parseMenuXml → ${result.size} items: ${result.map { it.key }}")
        return result
    }

    /**
     * Extracts a value from a JavaScript-style variable response:
     *   var value="1080P30";
     * Returns null if the key is not found.
     */
    private fun parseVarValue(body: String, key: String): String? {
        val marker = "var $key=\""
        val start  = body.indexOf(marker)
        if (start < 0) return null
        val valStart = start + marker.length
        val end      = body.indexOf('"', valStart)
        if (end < 0) return null
        return body.substring(valStart, end)
    }
}
