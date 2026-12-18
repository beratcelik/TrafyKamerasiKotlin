package tr.trafy.kamera.ui.viewmodel

import android.app.Application
import android.net.Network
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import tr.trafy.kamera.data.handshake.DashcamHandshakeManager
import tr.trafy.kamera.data.media.EeasytechCleanupLock
import tr.trafy.kamera.data.media.HiDvrRecordingWatch
import tr.trafy.kamera.data.media.RecordingIssue
import tr.trafy.kamera.data.model.ChipsetProtocol
import tr.trafy.kamera.data.model.DeviceInfo
import tr.trafy.kamera.data.model.FailureReason
import tr.trafy.kamera.data.model.HandshakeResult
import tr.trafy.kamera.data.allwinner.AllwinnerNetwork
import tr.trafy.kamera.data.allwinner.AllwinnerSessionHolder
import tr.trafy.kamera.data.generalplus.GeneralplusSession
import tr.trafy.kamera.data.network.DashcamHttpClient
import tr.trafy.kamera.data.network.DashcamProcessNetwork
import tr.trafy.kamera.data.settings.LastConnectedDevicePreferences
import tr.trafy.kamera.data.network.WifiIpProvider
import tr.trafy.kamera.data.wifi.DashcamWifiManager
import tr.trafy.kamera.data.wifi.KnownDashcamSsids
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

sealed class DashcamUiState {
    data object Idle : DashcamUiState()
    data object ScanningWifi : DashcamUiState()
    data class WifiFound(val networks: List<String>) : DashcamUiState()
    /**
     * [attempt] makes every request a distinct value. StateFlow drops equal
     * re-emissions, so with a singleton a second Connect tap after a denial
     * never re-launched HomeScreen's permission prompt — the button did nothing.
     */
    data class WifiPermissionRequired(val attempt: Int) : DashcamUiState()
    data object Connecting : DashcamUiState()
    data class Connected(val device: DeviceInfo) : DashcamUiState()
    data class Error(val reason: FailureReason) : DashcamUiState()
}

class DashcamViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "Trafy.ViewModel"
        private const val SCAN_TIMEOUT_MS = 12_000L
        private const val DHCP_SETTLE_DELAY_MS = 1_500L

        // After a scan finds no cam, keep rescanning for ~3 min (see
        // startDashcamWatch). 30 s apart stays inside Android's foreground
        // budget of 4 scans per 2 min; a throttled scan still returns the
        // system's own periodically refreshed results.
        private const val DASHCAM_WATCH_INTERVAL_MS = 30_000L
        private const val DASHCAM_WATCH_ATTEMPTS = 6

        // Dashcam APs (notably Trafy Uno's CarDV firmware) periodically drop
        // Wi-Fi clients during streaming/downloads. The OS reports this as
        // NetworkCallback.onLost and revokes the bound network. We auto-fire
        // connect() to reattach transparently; cap the rate so a truly-gone
        // dashcam (user drove away) eventually surfaces the error.
        private const val AUTO_RECONNECT_DELAY_MS = 1_500L
        private const val AUTO_RECONNECT_WINDOW_MS = 90_000L
        private const val MAX_AUTO_RECONNECTS_IN_WINDOW = 4

        // Easytech firmware (HI3516CV610-B-FV-CARRECORDER class, e.g. Trafy
        // Tres Pro) has TWO timers that drop the Wi-Fi AP:
        //   - HTTP idle (~50s) — the cam's HTTP server stops responding,
        //     then the AP disassociates clients.
        //   - AP watchdog (~5min) — independent of HTTP idle. The cam
        //     voices "wifi hotspot is off" and disables the AP entirely
        //     (SSID disappears from the air, doesn't come back).
        //
        // The OEM Easytech app (PCAP captured 2026-06-17) defeats both by
        // pinging two endpoints every ~5s as a pair:
        //   GET /app/getdeviceattr
        //   GET /app/getparamvalue?param=rec
        // Sending only `getparamvalue` at 20s beat the HTTP idle timer but
        // did NOT prevent the 5-min AP watchdog — observed empirically:
        // cam dropped at 5min 25s of active 20s pings. `getdeviceattr`
        // appears to be the endpoint the AP watchdog actually listens for.
        // We mirror the OEM pattern exactly.
        private const val EASYTECH_KEEPALIVE_INTERVAL_MS = 5_000L

        // MStar / Hime3 (Trafy Tres) sleeps its Wi-Fi AP shortly after the last
        // client request — with no app talking to it the hotspot disappears
        // from scans entirely. The OEM Waycam app keeps it awake by POSTing
        // `Config.cgi?action=set&property=Heartbeat` on a timer
        // (WaycamHeartbeatManager). We mirror that; 5s matches the Easytech tick.
        private const val MSTAR_KEEPALIVE_INTERVAL_MS = 5_000L
    }

    private val manager = DashcamHandshakeManager(
        wifiIpProvider = WifiIpProvider(application),
    )

    private val wifiManager = DashcamWifiManager(application)

    private val _uiState = MutableStateFlow<DashcamUiState>(DashcamUiState.Idle)
    val uiState: StateFlow<DashcamUiState> = _uiState.asStateFlow()

    /** Counter behind [DashcamUiState.WifiPermissionRequired.attempt]. */
    private var permissionRequestCount = 0

    /** True while [startDashcamWatch] keeps rescanning behind a "no dashcam found" error. */
    private val _searchingInBackground = MutableStateFlow(false)
    val searchingInBackground: StateFlow<Boolean> = _searchingInBackground.asStateFlow()

    /** Why a connected HiSilicon cam isn't recording, or null. Shown on Home. */
    val recordingIssue: StateFlow<RecordingIssue?> = HiDvrRecordingWatch.issue

    private var dashcamWatchJob: Job? = null

    /** Between ON_STOP and the next ON_RESUME; the watch doesn't run in the background. */
    private var appStopped = false

    /**
     * One-shot guard for [ensureRecording]. HomeScreen's
     * `LaunchedEffect(uiState)` re-fires every time HomeScreen re-enters
     * composition — including the brief stack-pop pass that Compose does
     * when the user dismisses the app from a different tab. Without this
     * flag, every such re-entry would push another rec=1 at the cam.
     *
     * Reset whenever the cam connection drops (Wi-Fi loss → onConnectionLost),
     * so the next successful handshake gets one fresh rec=1.
     */
    @Volatile private var ensuredRecordingForCurrentSession: Boolean = false

    /** The Network object obtained after WifiNetworkSpecifier connection (API 29+).
     *  Null on legacy path or when already connected manually. Exposed for LiveViewModel. */
    private val _connectedNetwork = MutableStateFlow<Network?>(null)
    val connectedNetwork: StateFlow<Network?> = _connectedNetwork.asStateFlow()

    private val connectivityManager =
        DashcamProcessNetwork.connectivityManager(application)

    init {
        // The app's primary job is to be paired with a dashcam, so kick off the
        // scan/connect flow as soon as the ViewModel is created — no manual
        // "Bağlan" tap required. Runs once per process; explicit disconnect
        // returns to Idle and stays there because init won't fire again.
        Log.i(TAG, "init: auto-triggering connect()")
        connect()
    }

    // ── Public API ──────────────────────────────────────────────────────────────

    /**
     * Main entry point. Runs the full flow:
     *   already-on-dashcam (by SSID, else by subnet) → skip scan
     *   Wi-Fi off → explain
     *   no permission → request permission
     *   Location toggle off → explain
     *   scan → auto-connect (1 result), show picker (multiple results), or keep
     *   rescanning behind the error card (none)
     */
    fun connect() {
        val current = _uiState.value
        if (current is DashcamUiState.Connecting || current is DashcamUiState.ScanningWifi) {
            Log.w(TAG, "connect() ignored — already in $current")
            return
        }
        stopDashcamWatch()

        viewModelScope.launch {
            // Backstop before anything opens a socket. Live preview and in-app
            // playback pin the whole process to the cam's network; if that
            // network died while they held it (cam power-cycled, AP dropped),
            // every socket here fails instantly with ENONET and no amount of
            // rebinding the per-client socket factories below can help. Drop a
            // dead pin first so the handshake gets a usable route.
            if (DashcamProcessNetwork.clearIfStale(connectivityManager)) {
                Log.w(TAG, "connect: cleared a stale process network binding before handshake")
            }

            // ── Fast path: already on dashcam WiFi ─────────────────────────────
            val currentSsid = wifiManager.getCurrentDashcamSsid()
            if (currentSsid != null) {
                Log.i(TAG, "Already on dashcam WiFi: $currentSsid — skipping scan")
                // Bind all network clients to the Wi-Fi network explicitly. Without this, raw
                // TCP sockets (e.g. Allwinner) are routed via cellular when mobile data is
                // active, even though the dashcam AP is reachable over Wi-Fi.
                val wifiNetwork = wifiManager.getCurrentWifiNetwork()
                if (wifiNetwork != null) {
                    Log.i(TAG, "Binding network clients to Wi-Fi network $wifiNetwork")
                    DashcamHttpClient.bindToNetwork(wifiNetwork)
                    GeneralplusSession.bindToNetwork(wifiNetwork)
                    AllwinnerNetwork.bindToNetwork(wifiNetwork)
                    _connectedNetwork.update { wifiNetwork }
                } else {
                    Log.w(TAG, "getCurrentWifiNetwork() returned null — proceeding unbound")
                }
                _uiState.update { DashcamUiState.Connecting }
                proceedWithHandshake(network = wifiNetwork, knownSsid = currentSsid)
                return@launch
            }

            // ── Fast path: on a dashcam subnet but the SSID is unreadable ──────
            // Without location permission, or with the Location toggle off, Android
            // reports the SSID as <unknown ssid>, so the check above misses a user who
            // joined the cam hotspot in system Wi-Fi settings (report #7: Redmi,
            // Android 13). Link addresses aren't redacted — probe by subnet instead,
            // and fall back to the normal flow quietly if it isn't really a cam.
            val subnetWifi = wifiManager.findUnvalidatedDashcamSubnetWifi()
            if (subnetWifi != null) {
                Log.i(TAG, "SSID not identifiable, but Wi-Fi ${subnetWifi.network} has dashcam-subnet IP " +
                    "${subnetWifi.clientIp} (${subnetWifi.protocol}) — probing handshake")
                bindNetworkClients(subnetWifi.network)
                _uiState.update { DashcamUiState.Connecting }
                // When the gateway is the cam's own IP the phone really is on the cam
                // hotspot, so report the handshake failure itself — a permission or
                // Location message would send the user the wrong way.
                val connected = proceedWithHandshake(
                    network       = subnetWifi.network,
                    clientIp      = subnetWifi.clientIp,
                    waitForDhcp   = false,
                    reportFailure = subnetWifi.gatewayMatches,
                )
                if (connected) return@launch
                bindNetworkClients(null)
                if (subnetWifi.gatewayMatches) return@launch
                Log.w(TAG, "Subnet probe handshake failed — continuing with the scan flow")
            }

            // ── Wi-Fi radio check ───────────────────────────────────────────────
            if (!wifiManager.isWifiEnabled()) {
                Log.w(TAG, "Wi-Fi is off")
                _uiState.update { DashcamUiState.Error(FailureReason.WIFI_DISABLED) }
                return@launch
            }

            // ── Scan permission check ───────────────────────────────────────────
            if (!wifiManager.hasScanPermission()) {
                Log.i(TAG, "Scan permission not granted — requesting")
                permissionRequestCount += 1
                _uiState.update { DashcamUiState.WifiPermissionRequired(permissionRequestCount) }
                return@launch
            }

            // ── Location toggle check ───────────────────────────────────────────
            // A scan sees nothing while Location is off (startScan() → false, empty
            // cached results) — say so instead of reporting "no dashcam found".
            if (!wifiManager.isLocationEnabled()) {
                Log.w(TAG, "Location services are off — a scan can't see the cam hotspot")
                _uiState.update { DashcamUiState.Error(FailureReason.LOCATION_SERVICES_OFF) }
                return@launch
            }

            // ── Scan ────────────────────────────────────────────────────────────
            _uiState.update { DashcamUiState.ScanningWifi }
            Log.i(TAG, "State → ScanningWifi")
            onScanResults(scanWithTimeout())
        }
    }

    /** Permissions HomeScreen requests when the state is [DashcamUiState.WifiPermissionRequired]. */
    fun scanPermissions(): Array<String> = wifiManager.scanPermissions()

    /**
     * Called by HomeScreen when the permission prompt closes. Re-checks what was actually
     * granted — "Approximate" location alone can't scan — and either resumes connecting
     * or explains the denial.
     */
    fun onScanPermissionResult() {
        if (_uiState.value !is DashcamUiState.WifiPermissionRequired) return
        if (wifiManager.hasScanPermission()) {
            Log.i(TAG, "Scan permission granted — resuming connect()")
            connect()
        } else {
            Log.w(TAG, "Scan permission denied")
            _uiState.update { DashcamUiState.Error(FailureReason.WIFI_PERMISSION_DENIED) }
        }
    }

    /**
     * Called on every ON_RESUME. Retries a failed connect only when what blocked it has
     * changed while the user was away (Location turned on, permission granted in app
     * settings, cam Wi-Fi joined in system settings). Never retries blindly, so coming back
     * from a permission prompt or the Wi-Fi picker can't loop the prompt.
     */
    fun onAppResumed() {
        appStopped = false
        val reason = (_uiState.value as? DashcamUiState.Error)?.reason ?: return
        // Only signals connect() resolves without a permission prompt: a readable cam SSID
        // implies the permission is held, and a gateway-matched subnet probe reports its own
        // failure instead of falling through to the prompt.
        val onCamWifi = wifiManager.getCurrentDashcamSsid() != null ||
            wifiManager.findUnvalidatedDashcamSubnetWifi()?.gatewayMatches == true
        val unblocked = when (reason) {
            FailureReason.WIFI_DISABLED          -> wifiManager.isWifiEnabled()
            FailureReason.LOCATION_SERVICES_OFF  -> wifiManager.isLocationEnabled() || onCamWifi
            FailureReason.WIFI_PERMISSION_DENIED -> wifiManager.hasScanPermission() || onCamWifi
            FailureReason.NO_DASHCAM_FOUND,
            FailureReason.WIFI_NOT_CONNECTED,
            FailureReason.IP_NOT_OBTAINED        -> onCamWifi
            else                                 -> false
        }
        if (unblocked) {
            Log.i(TAG, "onAppResumed: $reason no longer blocking — retrying connect()")
            connect()
        } else if (reason == FailureReason.NO_DASHCAM_FOUND && dashcamWatchJob?.isActive != true) {
            // Back from Wi-Fi settings, or from restarting the cam: look again.
            startDashcamWatch()
        }
    }

    /** Called on every ON_STOP: no background rescans or connect prompts. */
    fun onAppStopped() {
        appStopped = true
        stopDashcamWatch()
    }

    /** Called when the user picks a network from the WifiFound list. */
    fun selectWifi(ssid: String) {
        Log.i(TAG, "selectWifi: $ssid")
        viewModelScope.launch {
            _uiState.update { DashcamUiState.Connecting }
            connectToSsid(ssid)
        }
    }

    /**
     * Tells the cam to (re-)start SD recording. Idempotent — if recording is
     * already running, the cam happily ack's and the call is a no-op. Fired
     * by HomeScreen when the user lands on the main page so any mode that
     * paused recording (Live preview's `enterrecorder`, etc.) can't leak a
     * permanently-paused cam.
     *
     * Easytech gets a blind `rec=1`. HiSilicon gets [HiDvrRecordingWatch]:
     * read the work state, start the cam if it's idle, and report why it
     * still won't record ([recordingIssue]). GeneralPlus resumes on screen
     * exit.
     */
    fun ensureRecording() {
        val device = (_uiState.value as? DashcamUiState.Connected)?.device ?: return
        if (device.protocol == ChipsetProtocol.HI_DVR) {
            // HiSilicon: check the cam is really recording and restart it if
            // not (report #39). While Home shows a "not recording" notice,
            // every Home visit checks again so the notice clears once fixed.
            if (ensuredRecordingForCurrentSession && HiDvrRecordingWatch.issue.value == null) return
            ensuredRecordingForCurrentSession = true
            viewModelScope.launch {
                HiDvrRecordingWatch.check(device.protocol.deviceIp, device.clientIp)
            }
            return
        }
        if (device.protocol != ChipsetProtocol.EEASYTECH) return
        // One-shot per session: HomeScreen's LaunchedEffect re-fires on
        // every recomposition (including brief stack-pop passes during
        // app dismiss), so without this we'd push rec=1 at the cam over
        // and over for the lifetime of one connection. The exit chains
        // already do their own rec=1 — this is a safety net for the
        // initial post-handshake state, not a continuous heartbeat.
        if (ensuredRecordingForCurrentSession) return
        ensuredRecordingForCurrentSession = true
        viewModelScope.launch {
            // Route through the cleanup lock so a sibling exit chain
            // mid-flight (Live→Settings→Media tab-walk while uiState
            // ticks) doesn't race with us. The dedupe window also covers
            // the case where exitLive's rec=1 just landed — we'll see
            // `ranRecently` and skip cheaply.
            if (EeasytechCleanupLock.ranRecently()) return@launch
            EeasytechCleanupLock.mutex.withLock {
                if (EeasytechCleanupLock.ranRecently()) return@withLock
                DashcamHttpClient.probe(
                    "http://${device.protocol.deviceIp}/app/setparamvalue?param=rec&value=1"
                )
                EeasytechCleanupLock.markCompletion()
            }
        }
    }

    fun disconnect() {
        Log.i(TAG, "disconnect() called")
        ensuredRecordingForCurrentSession = false
        HiDvrRecordingWatch.clear()
        stopDashcamWatch()
        stopEasytechKeepalive()
        stopMstarKeepalive()
        wifiManager.release()
        DashcamHttpClient.bindToNetwork(null)
        GeneralplusSession.bindToNetwork(null)
        AllwinnerNetwork.bindToNetwork(null)
        AllwinnerSessionHolder.clear()
        _connectedNetwork.update { null }
        _uiState.update { DashcamUiState.Idle }
    }

    // ── Dashcam watch ─────────────────────────────────────────────────────
    // Report #9 (Trafy Tres Pro): the scan saw no cam and the app gave up after
    // one try. A cam still raising its hotspot after power-on, or one the user
    // restarts because its hotspot switched itself off, was never picked up
    // without another tap. Keep rescanning behind the error card and connect
    // as soon as a cam shows up.

    private fun startDashcamWatch() {
        stopDashcamWatch()
        if (appStopped) return  // onAppResumed starts it on return
        _searchingInBackground.update { true }
        dashcamWatchJob = viewModelScope.launch {
            for (attempt in 1..DASHCAM_WATCH_ATTEMPTS) {
                delay(DASHCAM_WATCH_INTERVAL_MS)
                if (!isNoDashcamError()) break
                val found = scanWithTimeout()
                if (found.isNotEmpty() && isNoDashcamError()) {
                    Log.i(TAG, "Dashcam watch: $found appeared on rescan $attempt — connecting")
                    stopDashcamWatch()
                    // Own coroutine: stopDashcamWatch() must not cancel the connect.
                    viewModelScope.launch { onScanResults(found) }
                    return@launch
                }
            }
            Log.i(TAG, "Dashcam watch: stopped after $DASHCAM_WATCH_ATTEMPTS rescans or a state change")
            _searchingInBackground.update { false }
            dashcamWatchJob = null
        }
    }

    private fun stopDashcamWatch() {
        dashcamWatchJob?.cancel()
        dashcamWatchJob = null
        _searchingInBackground.update { false }
    }

    private fun isNoDashcamError(): Boolean =
        (_uiState.value as? DashcamUiState.Error)?.reason == FailureReason.NO_DASHCAM_FOUND

    // ── Easytech keep-alive ───────────────────────────────────────────────
    // Single in-flight job; replacing it cancels the prior loop.
    private var easytechKeepaliveJob: Job? = null

    private fun startEasytechKeepalive(deviceIp: String) {
        easytechKeepaliveJob?.cancel()
        Log.i(TAG, "Easytech keepalive: starting (${EASYTECH_KEEPALIVE_INTERVAL_MS / 1000}s tick) → $deviceIp")
        easytechKeepaliveJob = viewModelScope.launch {
            // First tick after a full interval — handshake/recovery/clock-sync
            // already touched the cam, no need to ping again immediately.
            delay(EASYTECH_KEEPALIVE_INTERVAL_MS)
            var failuresInARow = 0
            while (isActive) {
                // OEM pattern: getdeviceattr then getparamvalue?param=rec
                // back-to-back. `getdeviceattr` is the one that appears to
                // pet the AP watchdog. We fire both because the OEM does and
                // diverging on a non-obvious cam-side timer is a footgun.
                val attrBody = runCatching {
                    DashcamHttpClient.get("http://$deviceIp/app/getdeviceattr")
                }.getOrNull()
                val recBody = runCatching {
                    DashcamHttpClient.get("http://$deviceIp/app/getparamvalue?param=rec")
                }.getOrNull()
                if (attrBody == null && recBody == null) {
                    failuresInARow += 1
                    Log.w(TAG, "Easytech keepalive: both pings returned null (failuresInARow=$failuresInARow)")
                } else {
                    if (failuresInARow > 0) {
                        Log.i(TAG, "Easytech keepalive: recovered after $failuresInARow null tick(s)")
                    }
                    failuresInARow = 0
                    // Single quiet line per tick — body shapes are tiny.
                    Log.v(TAG, "Easytech keepalive: ok (rec=${recBody?.take(40)})")
                }
                delay(EASYTECH_KEEPALIVE_INTERVAL_MS)
            }
        }
    }

    private fun stopEasytechKeepalive() {
        if (easytechKeepaliveJob != null) {
            Log.i(TAG, "Easytech keepalive: stopping")
            easytechKeepaliveJob?.cancel()
            easytechKeepaliveJob = null
        }
    }

    // ── MStar keep-alive ──────────────────────────────────────────────────────
    // Single in-flight job; replacing it cancels the prior loop.
    private var mstarKeepaliveJob: Job? = null

    private fun startMstarKeepalive(deviceIp: String) {
        mstarKeepaliveJob?.cancel()
        Log.i(TAG, "MStar keepalive: starting (${MSTAR_KEEPALIVE_INTERVAL_MS / 1000}s tick) → $deviceIp")
        mstarKeepaliveJob = viewModelScope.launch {
            // First tick after a full interval — the handshake just touched the cam.
            delay(MSTAR_KEEPALIVE_INTERVAL_MS)
            var failuresInARow = 0
            while (isActive) {
                // The OEM's WaycamHeartbeatManager pings this exact endpoint to
                // stop the cam sleeping its AP. It's a lightweight set with no
                // value; the cam serves it alongside RTSP/settings traffic.
                val body = runCatching {
                    DashcamHttpClient.get("http://$deviceIp/cgi-bin/Config.cgi?action=set&property=Heartbeat")
                }.getOrNull()
                if (body == null) {
                    failuresInARow += 1
                    Log.w(TAG, "MStar keepalive: heartbeat returned null (failuresInARow=$failuresInARow)")
                } else {
                    if (failuresInARow > 0) Log.i(TAG, "MStar keepalive: recovered after $failuresInARow null tick(s)")
                    failuresInARow = 0
                    Log.v(TAG, "MStar keepalive: ok")
                }
                delay(MSTAR_KEEPALIVE_INTERVAL_MS)
            }
        }
    }

    private fun stopMstarKeepalive() {
        if (mstarKeepaliveJob != null) {
            Log.i(TAG, "MStar keepalive: stopping")
            mstarKeepaliveJob?.cancel()
            mstarKeepaliveJob = null
        }
    }

    override fun onCleared() {
        super.onCleared()
        wifiManager.release()
    }

    // ── Private helpers ─────────────────────────────────────────────────────────

    private suspend fun scanWithTimeout(): List<String> = try {
        withTimeout(SCAN_TIMEOUT_MS) { wifiManager.scanForDashcams() }
    } catch (e: TimeoutCancellationException) {
        Log.w(TAG, "Scan timed out")
        emptyList()
    }

    /** Auto-connects to a single cam, offers a picker for several, keeps watching for none. */
    private suspend fun onScanResults(found: List<String>) {
        when {
            found.isEmpty() -> {
                Log.w(TAG, "No dashcam SSIDs found")
                _uiState.update { DashcamUiState.Error(FailureReason.NO_DASHCAM_FOUND) }
                startDashcamWatch()
            }
            found.size == 1 -> {
                Log.i(TAG, "Single dashcam found: ${found.first()} — auto-connecting")
                _uiState.update { DashcamUiState.Connecting }
                connectToSsid(found.first())
            }
            else -> {
                Log.i(TAG, "Multiple dashcams found: $found — showing picker")
                _uiState.update { DashcamUiState.WifiFound(found) }
            }
        }
    }

    /** Routes (or, with null, un-routes) every dashcam client over [network]. */
    private fun bindNetworkClients(network: Network?) {
        DashcamHttpClient.bindToNetwork(network)
        GeneralplusSession.bindToNetwork(network)
        AllwinnerNetwork.bindToNetwork(network)
        _connectedNetwork.update { network }
    }

    private suspend fun connectToSsid(ssid: String) {
        Log.i(TAG, "connectToSsid: $ssid")
        when (val result = wifiManager.connectToDashcam(ssid)) {
            is DashcamWifiManager.ConnectResult.Success -> {
                _connectedNetwork.update { result.network }
                result.network?.let {
                    DashcamHttpClient.bindToNetwork(it)
                    GeneralplusSession.bindToNetwork(it)
                    AllwinnerNetwork.bindToNetwork(it)
                }
                proceedWithHandshake(result.network, knownSsid = ssid)
            }
            is DashcamWifiManager.ConnectResult.Failure -> {
                Log.e(TAG, "connectToSsid: WiFi connect failed for $ssid")
                _uiState.update { DashcamUiState.Error(FailureReason.WIFI_CONNECT_FAILED) }
            }
        }
    }

    /**
     * @param knownSsid the SSID the caller already knows (matched fast path, or picked from a
     *   scan) — kept when the OS redacts it, so product naming and credential lookups work.
     * @param clientIp the phone's IPv4 on [network] if already read from its LinkProperties.
     * @param reportFailure false for a speculative probe whose caller falls back to scanning,
     *   so a miss doesn't flash an error.
     * @return true when the handshake succeeded.
     */
    private suspend fun proceedWithHandshake(
        network: Network?,
        knownSsid: String? = null,
        clientIp: String? = null,
        waitForDhcp: Boolean = network != null,
        reportFailure: Boolean = true,
    ): Boolean {
        // Give the dashcam's DHCP server a moment to assign an IP to the phone
        if (waitForDhcp) {
            Log.i(TAG, "proceedWithHandshake: waiting ${DHCP_SETTLE_DELAY_MS}ms for DHCP")
            delay(DHCP_SETTLE_DELAY_MS)
        }
        // Prefer the address on the cam network itself over "first wlan* interface",
        // which can be the phone's own hotspot or Wi-Fi Direct interface.
        val ip = clientIp ?: network?.let { wifiManager.ipv4Of(it) }
        Log.i(TAG, "proceedWithHandshake: calling manager.connect() (clientIp=${ip ?: "from wlan interface"})")
        return when (val result = manager.connect(clientIpOverride = ip)) {
            is HandshakeResult.Success -> {
                // Stamp the connected SSID onto the DeviceInfo so the rest of
                // the app (TrafyModelIdentifier in particular) can identify
                // products whose firmware doesn't expose a model string —
                // Easytech-based cams only advertise a feature bitmask over
                // HTTP, so the SSID prefix is our only distinguishing signal.
                val ssid = wifiManager.getCurrentDashcamSsid()
                    ?: knownSsid
                    ?: advertisedSsid(result.deviceInfo)
                val device = result.deviceInfo.copy(ssid = ssid)
                Log.i(TAG, "Handshake SUCCESS: $device")
                _uiState.update { DashcamUiState.Connected(device) }
                // Remember this camera so bug/crash reports can name it later,
                // even after the phone leaves the dashcam hotspot.
                LastConnectedDevicePreferences.save(getApplication(), device)
                // And its hotspot name, so scans still find it after a rename.
                ssid?.let { KnownDashcamSsids.remember(getApplication(), it) }
                wifiManager.startWatchingConnection(network) { onConnectionLost() }

                // Push phone-local clock to the cam RTC. Fire-and-forget —
                // we don't block the UI on the time-sync call. Cams ship
                // with stale RTCs and lose time when powered off without a
                // backup battery, which produces wrong SD-card timestamps.
                // See [CamClockSync] for the per-chipset endpoint table.
                tr.trafy.kamera.data.time.CamClockSync.onNewConnection()
                viewModelScope.launch {
                    runCatching {
                        tr.trafy.kamera.data.time.CamClockSync
                            .syncFromPhoneClock(device.protocol)
                    }.onFailure {
                        Log.w(TAG, "cam clock sync threw: ${it.message}")
                    }
                }

                // Easytech-only: if the previous session was force-stopped
                // mid-`exitLive()` (during the mandatory 500ms gap between
                // `exitrecorder` and `rec=1`), the cam is wedged with no
                // recording. A raw `rec=1` from a cold session returns
                // `set fail`, so we re-prime the state machine with an
                // enter/exit/rec=1 sequence. No-op when the cam reports
                // REC=1 already — common case, no recording interruption.
                if (device.protocol ==
                    tr.trafy.kamera.data.model.ChipsetProtocol.EEASYTECH
                ) {
                    viewModelScope.launch {
                        runCatching {
                            tr.trafy.kamera.data.media.EeasytechLiveRepository()
                                .ensureRecordingAfterRelaunch(device.protocol.deviceIp)
                        }.onFailure {
                            Log.w(TAG, "Easytech recovery threw: ${it.message}")
                        }
                    }
                    startEasytechKeepalive(device.protocol.deviceIp)
                }
                // MStar sleeps its AP without a client heartbeat — keep it awake.
                if (device.protocol ==
                    tr.trafy.kamera.data.model.ChipsetProtocol.MSTAR
                ) {
                    startMstarKeepalive(device.protocol.deviceIp)
                }
                true
            }
            is HandshakeResult.Failure -> {
                Log.e(TAG, "Handshake FAILURE: ${result.reason}")
                if (reportFailure) _uiState.update { DashcamUiState.Error(result.reason) }
                false
            }
        }
    }

    /**
     * Easytech cams report their own hotspot name in `/app/getdeviceattr` (the call the
     * keepalive already makes every 5 s). Used when the OS hides the SSID — Location off
     * or denied — so TrafyModelIdentifier can still tell Trafy Dos Pro from Tres Pro.
     */
    private suspend fun advertisedSsid(device: DeviceInfo): String? {
        if (device.protocol != ChipsetProtocol.EEASYTECH) return null
        val body = DashcamHttpClient.get("http://${device.protocol.deviceIp}/app/getdeviceattr")
            ?: return null
        return runCatching { JSONObject(body).optJSONObject("info")?.optString("ssid") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    /** Sliding window of recent auto-reconnect timestamps (epoch ms). */
    private val autoReconnectTimestamps = mutableListOf<Long>()

    /** Invoked by [DashcamWifiManager] when the dashcam Wi-Fi disappears unexpectedly. */
    private fun onConnectionLost() {
        Log.w(TAG, "onConnectionLost: dashcam Wi-Fi dropped — clearing bindings")
        stopEasytechKeepalive()
        stopMstarKeepalive()
        // The process-wide pin goes too. Nothing should stay routed at a cam
        // network that just went away, and leaving it set is what used to make
        // the app unrecoverable without a force-stop.
        DashcamProcessNetwork.clear(connectivityManager)
        DashcamHttpClient.bindToNetwork(null)
        GeneralplusSession.bindToNetwork(null)
        AllwinnerNetwork.bindToNetwork(null)
        AllwinnerSessionHolder.clear()
        _connectedNetwork.update { null }
        // New connection ahead — let ensureRecording fire one fresh rec=1
        // when the next handshake succeeds.
        ensuredRecordingForCurrentSession = false
        HiDvrRecordingWatch.clear()

        val now = System.currentTimeMillis()
        autoReconnectTimestamps.removeAll { now - it > AUTO_RECONNECT_WINDOW_MS }
        if (autoReconnectTimestamps.size >= MAX_AUTO_RECONNECTS_IN_WINDOW) {
            Log.w(TAG, "onConnectionLost: ${autoReconnectTimestamps.size} auto-reconnects in last " +
                "${AUTO_RECONNECT_WINDOW_MS / 1000}s — giving up, user must reconnect manually")
            _uiState.update { DashcamUiState.Error(FailureReason.CONNECTION_LOST) }
            return
        }
        autoReconnectTimestamps.add(now)

        Log.i(TAG, "onConnectionLost: auto-reconnecting in ${AUTO_RECONNECT_DELAY_MS}ms " +
            "(attempt ${autoReconnectTimestamps.size}/$MAX_AUTO_RECONNECTS_IN_WINDOW per ${AUTO_RECONNECT_WINDOW_MS / 1000}s)")
        // Show the scan/connect spinner straight away so the user never sees
        // a stale "Connected" / "Error" between drop and recovery.
        _uiState.update { DashcamUiState.ScanningWifi }
        viewModelScope.launch {
            delay(AUTO_RECONNECT_DELAY_MS)
            // connect() guards against re-entry while in ScanningWifi/Connecting,
            // but our state is the freshly-set ScanningWifi which would block
            // it. Roll back to Idle right before firing so the normal flow runs.
            _uiState.update { DashcamUiState.Idle }
            connect()
        }
    }
}
