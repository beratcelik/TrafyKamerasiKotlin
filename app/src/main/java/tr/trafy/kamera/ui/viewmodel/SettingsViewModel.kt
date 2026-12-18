package tr.trafy.kamera.ui.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import tr.trafy.kamera.R
import tr.trafy.kamera.data.model.ChipsetProtocol
import tr.trafy.kamera.data.model.DeviceInfo
import tr.trafy.kamera.data.model.SettingItem
import tr.trafy.kamera.data.model.TrafyModelIdentifier
import tr.trafy.kamera.data.time.CamClockSync
import tr.trafy.kamera.data.settings.AllwinnerSettingsRepository
import tr.trafy.kamera.data.settings.EeasytechSettingsRepository
import tr.trafy.kamera.data.settings.GeneralplusSettingsRepository
import tr.trafy.kamera.data.media.GeneralplusSpeakerMute
import tr.trafy.kamera.data.settings.HiDvrSettingsRepository
import tr.trafy.kamera.data.settings.MstarSettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed class ApnDialogState {
    data object Hidden : ApnDialogState()
    data class Loaded(val apn: String, val user: String, val password: String) : ApnDialogState()
    data object Saving : ApnDialogState()
    data object Error : ApnDialogState()
}

sealed class WifiDialogState {
    data object Hidden : WifiDialogState()
    data object Loading : WifiDialogState()
    data class Loaded(val ssid: String, val password: String) : WifiDialogState()
    data object Saving : WifiDialogState()
    data object Error : WifiDialogState()
}

sealed class SettingsUiState {
    data object NotConnected : SettingsUiState()
    data object Loading : SettingsUiState()
    data class Loaded(val items: List<SettingItem>) : SettingsUiState()
    data class Applying(val items: List<SettingItem>) : SettingsUiState()
    data object Error : SettingsUiState()
}

/**
 * Action-feedback message kinds. SettingsScreen resolves each to a localized string.
 * [Raw] is a pass-through for device-sourced strings (HiDVR action responses) which
 * arrive already formatted from the camera and should not be translated.
 */
sealed class SettingsActionFeedback {
    data object FormatOk    : SettingsActionFeedback()
    /** The cam answered the format command with an error (card it can't format). */
    data object FormatFailed : SettingsActionFeedback()
    data object ResetOk     : SettingsActionFeedback()
    data object GenericOk   : SettingsActionFeedback()
    data object GenericFail : SettingsActionFeedback()
    /** Both initial attempt and the auto-retry failed — likely a connectivity drop. */
    data object NetworkUnavailable : SettingsActionFeedback()
    /** Camera ACKed the write but verify-readback shows it didn't take — firmware silently rejecting. */
    data object UnsupportedByCamera : SettingsActionFeedback()
    data object WifiSaved   : SettingsActionFeedback()
    data object ApnSaved    : SettingsActionFeedback()
    /** "Şimdi ayarla": the cam took the phone's date and time. */
    data object ClockSetOk     : SettingsActionFeedback()
    data object ClockSetFailed : SettingsActionFeedback()
    data class  Raw(val message: String) : SettingsActionFeedback()
    /** "Kamera Hakkında" summary — gets its own dialog title. */
    data class  AboutCamera(val message: String) : SettingsActionFeedback()
}

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "Trafy.SettingsVM"
        // Wait this long after a GP action fails before retrying. The dashcam
        // auto-reconnect path is ~1.5 s + Wi-Fi reattach ~3-5 s + DHCP settle
        // ~1.5 s, so 6 s comfortably covers a typical recovery.
        private const val GP_RETRY_DELAY_MS = 6_000L
    }

    private val _uiState = MutableStateFlow<SettingsUiState>(SettingsUiState.NotConnected)
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    /** Non-null while an action result (or error) should be shown to the user. */
    private val _actionFeedback = MutableStateFlow<SettingsActionFeedback?>(null)
    val actionFeedback: StateFlow<SettingsActionFeedback?> = _actionFeedback.asStateFlow()

    private val _wifiDialog = MutableStateFlow<WifiDialogState>(WifiDialogState.Hidden)
    val wifiDialog: StateFlow<WifiDialogState> = _wifiDialog.asStateFlow()

    private val _apnDialog = MutableStateFlow<ApnDialogState>(ApnDialogState.Hidden)
    val apnDialog: StateFlow<ApnDialogState> = _apnDialog.asStateFlow()

    /** When the cam last took the phone's clock on this connection ([CamClockSync]). */
    val clockSyncedAt: StateFlow<Long?> = CamClockSync.lastSyncedAt

    private val _clockSyncing = MutableStateFlow(false)
    val clockSyncing: StateFlow<Boolean> = _clockSyncing.asStateFlow()

    private var loadedForDevice: DeviceInfo? = null
    private var eeasyRepo: EeasytechSettingsRepository? = null
    private var hiDvrRepo: HiDvrSettingsRepository? = null
    private var mstarRepo: MstarSettingsRepository? = null
    private var generalplusRepo: GeneralplusSettingsRepository? = null
    private var allwinnerRepo: AllwinnerSettingsRepository? = null

    /**
     * Loads all settings from the camera. Idempotent — won't reload if already
     * loaded for the same device (unless an error occurred).
     * Picks the correct repository based on [device.protocol].
     */
    fun load(device: DeviceInfo) {
        if (loadedForDevice == device && _uiState.value is SettingsUiState.Loaded) {
            Log.d(TAG, "Already loaded for ${device.protocol.deviceIp} — skipping")
            return
        }
        loadedForDevice = device
        _uiState.update { SettingsUiState.Loading }
        Log.i(TAG, "Loading settings for ${device.protocol} @ ${device.protocol.deviceIp}")
        viewModelScope.launch {
            val items = fetchAll(device)
            if (items != null) {
                Log.i(TAG, "Loaded ${items.size} settings")
                _uiState.update { SettingsUiState.Loaded(items) }
            } else {
                Log.e(TAG, "Failed to load settings")
                _uiState.update { SettingsUiState.Error }
            }
        }
    }

    /**
     * Applies a new value for [key]. Shows Applying state while in-flight,
     * then updates the item in-place on success or restores on failure.
     */
    fun apply(key: String, newValue: String) {
        val device = loadedForDevice ?: return
        val current = currentItems() ?: return
        Log.i(TAG, "Applying $key = $newValue")
        _uiState.update { SettingsUiState.Applying(current) }
        viewModelScope.launch {
            val result = if (device.protocol == ChipsetProtocol.GENERALPLUS) {
                applyGpWithRetry(device, key, newValue)
            } else {
                if (applySetting(device, key, newValue)) ApplyResult.SUCCESS
                else ApplyResult.GENERIC_FAIL
            }
            if (result == ApplyResult.SUCCESS) {
                val updated = current.map { item ->
                    if (item.key == key) {
                        val label = item.options.find { it.value == newValue }?.label ?: newValue
                        item.copy(currentValue = newValue, currentValueLabel = label)
                    } else item
                }
                Log.i(TAG, "Applied $key=$newValue successfully")
                _uiState.update { SettingsUiState.Loaded(updated) }
            } else {
                Log.e(TAG, "Failed to apply $key=$newValue (result=$result)")
                _uiState.update { SettingsUiState.Loaded(current) }
                _actionFeedback.update {
                    when (result) {
                        ApplyResult.NETWORK_UNAVAILABLE  -> SettingsActionFeedback.NetworkUnavailable
                        ApplyResult.UNSUPPORTED          -> SettingsActionFeedback.UnsupportedByCamera
                        else                              -> SettingsActionFeedback.GenericFail
                    }
                }
            }
        }
    }

    /**
     * Executes an action-type item (Format SD Card, Factory Reset, etc.).
     * Shows Applying overlay while in-flight.
     */
    fun triggerAction(key: String) {
        val device = loadedForDevice ?: return
        val current = currentItems() ?: return
        _uiState.update { SettingsUiState.Applying(current) }
        viewModelScope.launch {
            when (device.protocol) {
                ChipsetProtocol.GENERALPLUS -> {
                    val result = applyWithGpRetry(device) {
                        getGeneralplusRepo().triggerAction(device.protocol.deviceIp, key)
                    }
                    _uiState.update { SettingsUiState.Loaded(current) }
                    _actionFeedback.update {
                        when (result) {
                            ApplyResult.SUCCESS -> when (key) {
                                "format"     -> SettingsActionFeedback.FormatOk
                                "reset.cgi?" -> SettingsActionFeedback.ResetOk
                                else          -> SettingsActionFeedback.GenericOk
                            }
                            ApplyResult.NETWORK_UNAVAILABLE -> SettingsActionFeedback.NetworkUnavailable
                            ApplyResult.UNSUPPORTED         -> SettingsActionFeedback.UnsupportedByCamera
                            ApplyResult.GENERIC_FAIL        -> SettingsActionFeedback.GenericFail
                        }
                    }
                }
                ChipsetProtocol.ALLWINNER_V853 -> {
                    _uiState.update { SettingsUiState.Loaded(current) }
                }
                ChipsetProtocol.EEASYTECH -> {
                    val result = getEeasyRepo().executeAction(device.protocol.deviceIp, key)
                    _uiState.update { SettingsUiState.Loaded(current) }
                    _actionFeedback.update {
                        when {
                            result == null         -> SettingsActionFeedback.GenericFail
                            key == "format"        -> SettingsActionFeedback.FormatOk
                            key == "reset.cgi?"    -> SettingsActionFeedback.ResetOk
                            else                   -> SettingsActionFeedback.GenericOk
                        }
                    }
                }
                ChipsetProtocol.MSTAR -> {
                    _uiState.update { SettingsUiState.Loaded(current) }
                    if (key == "getdeviceattr.cgi?") {
                        // "About Camera": MStar exposes model/firmware via the
                        // Camera.Menu.DevInfo.* fields, not HiDvr's var-pair body.
                        val info = getMstarRepo().fetchDeviceInfo(device.protocol.deviceIp)
                        _actionFeedback.update {
                            SettingsActionFeedback.AboutCamera(formatAboutCameraMstar(info, device))
                        }
                    } else {
                        val result = getMstarRepo().executeAction(device.protocol.deviceIp, key)
                        if (result != null && key == "reset.cgi?") {
                            // Factory reset reverts the hotspot to the default
                            // password — forget any remembered custom one so the
                            // app reconnects with the default straight away
                            // instead of burning a wrong-password retry first.
                            tr.trafy.kamera.data.wifi.DashcamWifiCredentials
                                .forget(getApplication(), device.ssid.orEmpty())
                        }
                        _actionFeedback.update {
                            when {
                                result == null      -> SettingsActionFeedback.GenericFail
                                key == "format"     -> SettingsActionFeedback.FormatOk
                                key == "reset.cgi?" -> SettingsActionFeedback.ResetOk
                                else                -> SettingsActionFeedback.GenericOk
                            }
                        }
                    }
                }
                else -> if (key == HiDvrSettingsRepository.KEY_FORMAT) {
                    val ip = device.protocol.deviceIp
                    val result = getHiDvrRepo().formatSdCard(ip)
                    _uiState.update { SettingsUiState.Loaded(current) }
                    _actionFeedback.update {
                        when (result) {
                            HiDvrSettingsRepository.FormatResult.OK          -> SettingsActionFeedback.FormatOk
                            HiDvrSettingsRepository.FormatResult.REJECTED    -> SettingsActionFeedback.FormatFailed
                            HiDvrSettingsRepository.FormatResult.NO_RESPONSE -> SettingsActionFeedback.GenericFail
                        }
                    }
                    // Refresh Home's "not recording" notice: the card the cam
                    // couldn't use may be fine now.
                    if (result == HiDvrSettingsRepository.FormatResult.OK) {
                        tr.trafy.kamera.data.media.HiDvrRecordingWatch.check(
                            deviceIp       = ip,
                            clientIp       = device.clientIp,
                            verifyAttempts = tr.trafy.kamera.data.media.HiDvrRecordingWatch.VERIFY_ATTEMPTS_AFTER_FORMAT,
                        )
                    }
                } else {
                    val result = getHiDvrRepo().executeAction(device.protocol.deviceIp, key)
                    _uiState.update { SettingsUiState.Loaded(current) }
                    _actionFeedback.update {
                        if (result != null) {
                            val trimmed = result.trim()
                            when {
                                key == "reset.cgi?"           -> SettingsActionFeedback.ResetOk
                                key == "getdeviceattr.cgi?"   ->
                                    SettingsActionFeedback.AboutCamera(formatAboutCamera(trimmed, device))
                                trimmed.isEmpty()             -> SettingsActionFeedback.GenericOk
                                else                          -> SettingsActionFeedback.Raw(trimmed)
                            }
                        } else SettingsActionFeedback.GenericFail
                    }
                }
            }
        }
    }

    fun clearActionFeedback() { _actionFeedback.update { null } }

    /**
     * "Şimdi ayarla" on the Date and Time row: sets the cam's clock from the
     * phone again, on top of the automatic set at every connect (report #50).
     */
    fun syncClockNow() {
        val device = loadedForDevice ?: return
        if (_clockSyncing.value) return
        _clockSyncing.value = true
        viewModelScope.launch {
            val ok = runCatching { CamClockSync.syncFromPhoneClock(device.protocol) }
                .onFailure { Log.w(TAG, "clock sync threw: ${it.message}") }
                .getOrDefault(false)
            _clockSyncing.value = false
            _actionFeedback.update {
                if (ok) SettingsActionFeedback.ClockSetOk else SettingsActionFeedback.ClockSetFailed
            }
        }
    }

    /** Opens the Wi-Fi password dialog and fetches current settings from the camera. */
    fun openWifiSettings() {
        val device = loadedForDevice ?: return
        _wifiDialog.update { WifiDialogState.Loading }
        viewModelScope.launch {
            when (device.protocol) {
                ChipsetProtocol.GENERALPLUS -> {
                    val settings = getGeneralplusRepo().getWifiSettings(device.protocol.deviceIp)
                    _wifiDialog.update {
                        if (settings != null) WifiDialogState.Loaded(settings.ssid, settings.password)
                        else WifiDialogState.Error
                    }
                }
                ChipsetProtocol.ALLWINNER_V853 -> {
                    val pair = getAllwinnerRepo().getWifiSettingsFromCache()
                    _wifiDialog.update {
                        if (pair != null) WifiDialogState.Loaded(pair.first, pair.second)
                        else WifiDialogState.Error
                    }
                }
                ChipsetProtocol.EEASYTECH -> {
                    // The OEM Waycam app never queries the cam for current Wi-Fi
                    // settings — there's no `getwifi` endpoint, only the write
                    // path (`/app/setwifi?wifissid=` and `?wifipwd=`). Use the
                    // SSID we're connected to and leave the password blank for
                    // the user to type a new one.
                    val ssid = device.ssid.orEmpty()
                    _wifiDialog.update { WifiDialogState.Loaded(ssid, "") }
                }
                ChipsetProtocol.MSTAR -> {
                    // MStar Config.cgi has no get-wifi endpoint either — SSID and
                    // password are only written (together). Seed with the current
                    // SSID and a blank password for the user to fill in.
                    val ssid = device.ssid.orEmpty()
                    _wifiDialog.update { WifiDialogState.Loaded(ssid, "") }
                }
                else -> {
                    val settings = getHiDvrRepo().getWifiSettings(device.protocol.deviceIp)
                    _wifiDialog.update {
                        if (settings != null) WifiDialogState.Loaded(settings.ssid, settings.password)
                        else WifiDialogState.Error
                    }
                }
            }
        }
    }

    /** Saves a new password to the camera. */
    fun saveWifiPassword(ssid: String, newPassword: String) {
        val device = loadedForDevice ?: return
        val current = (_wifiDialog.value as? WifiDialogState.Loaded) ?: return
        _wifiDialog.update { WifiDialogState.Saving }
        viewModelScope.launch {
            val ok = when (device.protocol) {
                ChipsetProtocol.GENERALPLUS ->
                    getGeneralplusRepo().setWifiPassword(device.protocol.deviceIp, newPassword)
                ChipsetProtocol.ALLWINNER_V853 ->
                    getAllwinnerRepo().setWifiAp(device.protocol.deviceIp, ssid, newPassword)
                ChipsetProtocol.EEASYTECH ->
                    getEeasyRepo().setWifiPassword(device.protocol.deviceIp, ssid, newPassword)
                ChipsetProtocol.MSTAR ->
                    getMstarRepo().setWifi(device.protocol.deviceIp, ssid, newPassword)
                else ->
                    getHiDvrRepo().setWifiPassword(device.protocol.deviceIp, ssid, newPassword)
            }
            // On success the dialog closes — the WifiSaved snackbar/dialog
            // tells the user what happened, and keeping the modal open after
            // a successful write would obscure that feedback. Errors stay
            // visible so the user can retry.
            _wifiDialog.update {
                if (ok) WifiDialogState.Hidden
                else WifiDialogState.Error
            }
            if (ok) {
                // Remember the new password so the app can auto-reconnect after
                // the cam restarts its AP — otherwise it only knows the factory
                // default and the user would be locked out of their own camera.
                tr.trafy.kamera.data.wifi.DashcamWifiCredentials
                    .remember(getApplication(), ssid, newPassword)
                // A renamed hotspot no longer matches the factory SSID keywords;
                // without this the next scan reports "no dashcam found".
                tr.trafy.kamera.data.wifi.KnownDashcamSsids
                    .remember(getApplication(), ssid)
                _actionFeedback.update { SettingsActionFeedback.WifiSaved }
            }
        }
    }

    /** Opens the APN configuration dialog (Allwinner only). */
    fun openApnDialog() {
        val device = loadedForDevice ?: return
        if (device.protocol != ChipsetProtocol.ALLWINNER_V853) return
        val (apn, user, pass) = getAllwinnerRepo().getApnFromCache()
        _apnDialog.update { ApnDialogState.Loaded(apn, user, pass) }
    }

    /** Saves new APN settings to the camera (Allwinner only). */
    fun saveApn(apn: String, user: String, password: String) {
        val device = loadedForDevice ?: return
        if (device.protocol != ChipsetProtocol.ALLWINNER_V853) return
        _apnDialog.update { ApnDialogState.Saving }
        viewModelScope.launch {
            val ok = getAllwinnerRepo().setApn(device.protocol.deviceIp, apn, user, password)
            _apnDialog.update {
                if (ok) ApnDialogState.Loaded(apn, user, password)
                else ApnDialogState.Error
            }
            if (ok) _actionFeedback.update { SettingsActionFeedback.ApnSaved }
        }
    }

    fun dismissApnDialog() { _apnDialog.update { ApnDialogState.Hidden } }

    fun dismissWifiDialog() { _wifiDialog.update { WifiDialogState.Hidden } }

    /** Forces a fresh reload from the camera (e.g. after an error). */
    fun reload(device: DeviceInfo) {
        loadedForDevice = null
        load(device)
    }

    /**
     * Called when the user leaves the Settings screen.
     * For Easytech devices, tells the camera to exit settings mode.
     *
     * Run on a long-lived application-scoped coroutine so the cleanup
     * survives activity destruction. If we used `viewModelScope.launch`
     * here, killing the app from the Settings screen would cancel the
     * HTTP call mid-flight and leave the cam stuck in settings mode
     * (showing "continue in app" on its OWN display until power-cycled).
     */
    fun onLeave() {
        val device = loadedForDevice ?: return
        if (device.protocol == ChipsetProtocol.EEASYTECH) {
            val ip = device.protocol.deviceIp
            cleanupScope.launch {
                kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                    getEeasyRepo().exitSettings(ip)
                }
            }
        }
    }

    /**
     * Application-scoped supervisor + IO dispatcher. Coroutines launched
     * here survive `ViewModel.onCleared()` and `Activity.onDestroy()` — the
     * exact lifetime window where viewModelScope would cut us off. Used
     * for cleanups that must reach the cam even if the user just killed
     * the app.
     */
    private val cleanupScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )

    // ── Repository dispatch ────────────────────────────────────────────────

    private suspend fun fetchAll(device: DeviceInfo): List<SettingItem>? =
        when (device.protocol) {
            ChipsetProtocol.EEASYTECH      -> getEeasyRepo().fetchAll(device.protocol.deviceIp)
            ChipsetProtocol.GENERALPLUS    -> getGeneralplusRepo().fetchAll(device.protocol.deviceIp)
            ChipsetProtocol.ALLWINNER_V853 -> getAllwinnerRepo().fetchAll(device.protocol.deviceIp)
            ChipsetProtocol.MSTAR          -> getMstarRepo().fetchAll(device.protocol.deviceIp)
            else                           -> getHiDvrRepo().fetchAll(device.protocol.deviceIp)
        }

    /** Result of a GP settings call, fine-grained enough to drive the user-facing feedback. */
    private enum class ApplyResult { SUCCESS, NETWORK_UNAVAILABLE, UNSUPPORTED, GENERIC_FAIL }

    /**
     * GP apply with one automatic retry. Only retries connection-class
     * failures — a firmware refusal (NAK or verify mismatch) won't change
     * by retrying, so we surface it as [ApplyResult.UNSUPPORTED] right away.
     */
    private suspend fun applyGpWithRetry(
        device: DeviceInfo,
        key: String,
        value: String,
    ): ApplyResult {
        // A speaker level saved while a clip played (report #46) must not
        // overwrite the one the user is choosing now.
        if (key == GeneralplusSpeakerMute.SETTING_ID.toString()) {
            GeneralplusSpeakerMute(getApplication()).forget()
        }
        val first = getGeneralplusRepo().applySettingWithOutcome(device.protocol.deviceIp, key, value)
        when (first) {
            GeneralplusSettingsRepository.ApplyOutcome.SUCCESS         -> return ApplyResult.SUCCESS
            GeneralplusSettingsRepository.ApplyOutcome.NAK,
            GeneralplusSettingsRepository.ApplyOutcome.VERIFY_FAILED   -> return ApplyResult.UNSUPPORTED
            GeneralplusSettingsRepository.ApplyOutcome.NO_CONNECTION   -> { /* fall through to retry */ }
        }
        Log.w(TAG, "GP apply: connection error — waiting for auto-reconnect then retrying once")
        kotlinx.coroutines.delay(GP_RETRY_DELAY_MS)
        val second = getGeneralplusRepo().applySettingWithOutcome(device.protocol.deviceIp, key, value)
        return when (second) {
            GeneralplusSettingsRepository.ApplyOutcome.SUCCESS         -> ApplyResult.SUCCESS
            GeneralplusSettingsRepository.ApplyOutcome.NAK,
            GeneralplusSettingsRepository.ApplyOutcome.VERIFY_FAILED   -> ApplyResult.UNSUPPORTED
            GeneralplusSettingsRepository.ApplyOutcome.NO_CONNECTION   -> ApplyResult.NETWORK_UNAVAILABLE
        }
    }

    /**
     * Wrapper that retries a GP triggerAction once on failure. triggerAction
     * still uses Boolean return — for Format/Reset we can't easily distinguish
     * connection vs cam-rejected, so we keep the existing retry-on-false logic.
     */
    private suspend fun applyWithGpRetry(
        device: DeviceInfo,
        action: suspend () -> Boolean,
    ): ApplyResult {
        val first = action()
        if (first) return ApplyResult.SUCCESS
        if (device.protocol != ChipsetProtocol.GENERALPLUS) return ApplyResult.GENERIC_FAIL
        Log.w(TAG, "GP action failed — waiting for auto-reconnect then retrying once")
        kotlinx.coroutines.delay(GP_RETRY_DELAY_MS)
        val second = action()
        return if (second) ApplyResult.SUCCESS else ApplyResult.NETWORK_UNAVAILABLE
    }

    private suspend fun applySetting(device: DeviceInfo, key: String, value: String): Boolean =
        when (device.protocol) {
            ChipsetProtocol.EEASYTECH      -> getEeasyRepo().applySetting(device.protocol.deviceIp, key, value)
            ChipsetProtocol.GENERALPLUS    -> getGeneralplusRepo().applySetting(device.protocol.deviceIp, key, value)
            ChipsetProtocol.ALLWINNER_V853 -> getAllwinnerRepo().applySetting(device.protocol.deviceIp, key, value)
            ChipsetProtocol.MSTAR          -> getMstarRepo().applySetting(device.protocol.deviceIp, key, value)
            else                           -> getHiDvrRepo().applySetting(device.protocol.deviceIp, key, value)
        }

    /**
     * Re-formats the cam's `getdeviceattr.cgi` body (which arrives as a stream
     * of `var key="value";` lines) into the human-friendly summary the
     * "Kamera Hakkında" dialog displays. Internal-only fields like
     * `boardversion`, `product`, `sp`, `soc` are dropped — they're meaningless
     * to end users and would only resurface the original "raw dump" UX.
     */
    private fun formatAboutCamera(rawBody: String, device: DeviceInfo): String {
        val ctx = getApplication<Application>()
        val attrs = parseVarPairs(rawBody)
        val unknown = ctx.getString(R.string.about_cam_unknown)
        val rawModel = attrs["model"]
        val modelLine = ctx.getString(R.string.about_cam_label_model) + ": " +
            TrafyModelIdentifier.displayName(device, rawModel ?: unknown)
        val softLine = ctx.getString(R.string.about_cam_label_software) + ": " +
            (attrs["softversion"] ?: unknown)
        val rtcLine = ctx.getString(R.string.about_cam_label_clock) + ": " +
            (attrs["rtc"] ?: unknown)
        return listOf(modelLine, softLine, rtcLine).joinToString("\n")
    }

    /**
     * "About Camera" summary for MStar devices. Model comes from
     * `Camera.Menu.DevInfo.model` (e.g. HY_3SENSOR_PARK_GPS) mapped to the Trafy
     * product name; firmware from `Camera.Menu.DevInfo.ver`. MStar DevInfo has
     * no RTC field, so no clock line (unlike the HiDvr summary).
     */
    private fun formatAboutCameraMstar(
        info: MstarSettingsRepository.DeviceInfoSummary,
        device: DeviceInfo,
    ): String {
        val ctx = getApplication<Application>()
        val unknown = ctx.getString(R.string.about_cam_unknown)
        val modelLine = ctx.getString(R.string.about_cam_label_model) + ": " +
            TrafyModelIdentifier.displayName(device, info.model ?: unknown)
        val softLine = ctx.getString(R.string.about_cam_label_software) + ": " +
            (info.softwareVersion ?: unknown)
        return listOf(modelLine, softLine).joinToString("\n")
    }

    private fun parseVarPairs(body: String): Map<String, String> {
        val regex = Regex("""var\s+(\w+)="([^"]*)";""")
        return regex.findAll(body).associate { it.groupValues[1] to it.groupValues[2] }
    }

    private fun getEeasyRepo(): EeasytechSettingsRepository =
        eeasyRepo ?: EeasytechSettingsRepository(getApplication()).also { eeasyRepo = it }

    private fun getHiDvrRepo(): HiDvrSettingsRepository =
        hiDvrRepo ?: HiDvrSettingsRepository(getApplication()).also { hiDvrRepo = it }

    private fun getMstarRepo(): MstarSettingsRepository =
        mstarRepo ?: MstarSettingsRepository(getApplication()).also { mstarRepo = it }

    private fun getGeneralplusRepo(): GeneralplusSettingsRepository =
        generalplusRepo ?: GeneralplusSettingsRepository(getApplication()).also { generalplusRepo = it }

    private fun getAllwinnerRepo(): AllwinnerSettingsRepository =
        allwinnerRepo ?: AllwinnerSettingsRepository().also { allwinnerRepo = it }

    // ── Helpers ────────────────────────────────────────────────────────────

    private fun currentItems(): List<SettingItem>? = when (val s = _uiState.value) {
        is SettingsUiState.Loaded   -> s.items
        is SettingsUiState.Applying -> s.items
        else                        -> null
    }
}
