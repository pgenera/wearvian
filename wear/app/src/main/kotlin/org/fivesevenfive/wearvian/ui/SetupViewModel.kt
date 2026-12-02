package org.fivesevenfive.wearvian.ui

import android.app.Application
import android.app.KeyguardManager
import android.os.SystemClock
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.fivesevenfive.wearvian.ble.CommandDispatcher
import org.fivesevenfive.wearvian.ble.CommandOutcome
import org.fivesevenfive.wearvian.ble.PairingManager
import org.fivesevenfive.wearvian.comms.CompanionEnrollmentClient
import org.fivesevenfive.wearvian.comms.CompanionInstall
import org.fivesevenfive.wearvian.comms.CompanionStatus
import org.fivesevenfive.wearvian.comms.EnrollmentContract
import org.fivesevenfive.wearvian.complication.ComplicationRefresher
import org.fivesevenfive.wearvian.crypto.KeyManager
import org.fivesevenfive.wearvian.crypto.SharedSecretCache
import org.fivesevenfive.wearvian.protocol.ActiveCommandFrames
import org.fivesevenfive.wearvian.service.PresenceService
import org.fivesevenfive.wearvian.service.VehicleModel
import org.fivesevenfive.wearvian.service.VehicleStatus
import org.fivesevenfive.wearvian.store.DebugOverrides
import org.fivesevenfive.wearvian.store.Enrollment
import org.fivesevenfive.wearvian.store.EnrollmentStore
import org.fivesevenfive.wearvian.store.SettingsStore
import org.fivesevenfive.wearvian.store.TelemetryStore
import org.fivesevenfive.wearvian.store.VehicleAddressStore
import org.fivesevenfive.wearvian.tile.TileRefresher
import org.fivesevenfive.wearvian.store.logPersistentState
import org.fivesevenfive.wearvian.util.DeviceName
import org.fivesevenfive.wearvian.util.loge
import org.fivesevenfive.wearvian.util.logi
import org.fivesevenfive.wearvian.util.logw

enum class Phase { LOADING, NEEDS_SETUP, NEEDS_COMPANION, AWAITING_COMPANION, ENROLLED, PAIRING, BONDED, ERROR }

data class SetupUiState(
    val phase: Phase = Phase.LOADING,
    val detail: String? = null,
    val presenceRunning: Boolean = false,
    /** Command codes currently being sent over BLE — drives the in-flight throb on each button. */
    val inFlight: Set<Int> = emptySet(),
    /** Whether the watch has a secure lock set; if not, the anti-theft gating can't engage. */
    val deviceSecure: Boolean = true,
    /** Service is running but idling passively (BLE down, watching for the vehicle's approach). */
    val presencePassive: Boolean = false,
    /** Whether the mobile key is armed (intent). With [presenceRunning]/[presencePassive] this
     *  gives the tri-state: off / active (running) / passive (idling, watching for approach). */
    val keyArmed: Boolean = false,
    /** Effective truck mode: enrolled vehicle is an R1T (by VIN) OR the debug [forceR1t] override is
     *  on. Drives the rear-closure UI: R1T shows a tailgate (open only) vs the R1S hatch (open+close). */
    val isTruck: Boolean = false,
    /** Debug-only override that forces [isTruck] on regardless of VIN — for testing the R1T UI. */
    val forceR1t: Boolean = false,
    /** Registered with Rivian as a WATCH key (no passive lock/unlock — manual lock/unlock only) vs a
     *  phone key (full proximity). Lets the UI reflect the mode. */
    val asWatch: Boolean = false,
    /** Debug-only TRANSIENT override (Force WaaK): force watch-key behavior regardless of enrollment.
     *  In-memory only ([DebugOverrides]), never persisted. */
    val forceWatch: Boolean = false,
)

/** Minimum time a command tap throbs, so a fast live-session send still visibly registers. */
private const val COMMAND_MIN_INFLIGHT_MS = 600L

/** Wait before re-checking a companion capability that looked missing (sync can lag). */
private const val CAPABILITY_RECHECK_MS = 2_000L

/** Drives the full enroll -> pair -> presence flow and exposes UI state. */
class SetupViewModel(app: Application) : AndroidViewModel(app) {

    private val store = EnrollmentStore(app)
    private val settings = SettingsStore(app)
    private val keyManager = KeyManager()
    private val companion = CompanionEnrollmentClient(app)
    private val companionInstall = CompanionInstall(app)
    /** The running enrollment request (or stored-result pickup); null/inactive when idle. */
    private var enrollJob: Job? = null
    /** Checking whether the phone has the companion, before any request is sent. */
    private var checkJob: Job? = null
    /** Opening the companion's Play Store listing on the phone. */
    private var openJob: Job? = null
    /** The running request went out without the companion's capability ("It's installed"), so it may
     *  have reached a phone with nothing to answer it. Re-sent when the capability shows up. */
    private var sentWithoutCapability = false

    private val _state = mutableStateOf(SetupUiState())
    val state: State<SetupUiState> get() = _state

    /**
     * The companion app appearing on the phone (installed from the Play Store we opened) while the
     * "Get the phone app" screen is up: carry on with setup without another tap.
     */
    private val companionListener = CapabilityClient.OnCapabilityChangedListener { info ->
        if (info.nodes.isEmpty()) return@OnCapabilityChangedListener
        when {
            _state.value.phase == Phase.NEEDS_COMPANION -> {
                logi("companion capability appeared — continuing setup")
                checkJob?.cancel()
                sendEnrollmentRequest(withoutCapability = false)
            }
            _state.value.phase == Phase.AWAITING_COMPANION && sentWithoutCapability && enrollJob?.isActive == true -> {
                // The earlier request may have gone to a phone that couldn't answer it yet: send again.
                logi("companion capability appeared after a request without it — re-sending")
                enrollJob?.cancel()
                sendEnrollmentRequest(withoutCapability = false)
            }
        }
    }

    init {
        runCatching {
            Wearable.getCapabilityClient(app).addListener(companionListener, EnrollmentContract.CAP_PHONE)
        }.onFailure { logw("companion capability listener not registered", it) }
        logPersistentState(app) // log all persisted state + the transient switch on app startup
        // Live tri-state: when the presence service starts/stops or flips active↔passive (auto-
        // idle, or the proximity watch reviving it), reflect it on the BONDED screen without
        // waiting for a resume. Re-read keyArmed so off/active/passive stay consistent.
        viewModelScope.launch {
            PresenceService.running.collect { running ->
                if (_state.value.phase == Phase.BONDED) {
                    _state.value = _state.value.copy(presenceRunning = running, keyArmed = settings.keyArmed)
                }
            }
        }
        viewModelScope.launch {
            PresenceService.passive.collect { passive ->
                if (_state.value.phase == Phase.BONDED) {
                    _state.value = _state.value.copy(presencePassive = passive)
                }
            }
        }
    }

    fun refresh() {
        // An enrollment request is still waiting on the phone: keep "Check your phone" up rather
        // than flipping back to "Set up" (which would let a second request start).
        if (enrollJob?.isActive == true || checkJob?.isActive == true) {
            logi("refresh: enrollment in progress — leaving phase=${_state.value.phase}")
            return
        }
        val e = store.load()
        // Log key presence on every launch so persistence across app updates is
        // verifiable from logcat: enrolled+hasKey should stay true after an update.
        logi("refresh: enrolled=${e != null} hasKey=${keyManager.hasKey()} bonded=${e?.bonded} vin=${e?.vin}")
        // Waiting for the companion to be installed: check again (returning from the phone) rather
        // than dropping back to "Set up". Moves on to enrollment by itself once it's there.
        if (e == null && _state.value.phase == Phase.NEEDS_COMPANION) {
            startEnrollment()
            return
        }
        if (e == null) pickUpStoredResult()
        _state.value = when {
            e == null -> SetupUiState(Phase.NEEDS_SETUP)
            // Reflect the real foreground-service state so the toggle doesn't desync
            // when the UI recomposes (e.g. returning from the debug console).
            e.bonded -> {
                val running = PresenceService.isRunning
                // Armed but the service isn't running (e.g. killed) → bring it back so the
                // stay-alive passive watch is live; it idles itself if the car is away.
                if (settings.keyArmed && !running) PresenceService.start(getApplication())
                SetupUiState(
                    Phase.BONDED,
                    presenceRunning = running,
                    deviceSecure = isDeviceSecure(),
                    presencePassive = PresenceService.passive.value,
                    keyArmed = settings.keyArmed,
                    isTruck = VehicleModel.fromVin(e.vin).isTruck || settings.forceR1t,
                    forceR1t = settings.forceR1t,
                    asWatch = e.asWatch,
                    forceWatch = DebugOverrides.forceWatch,
                )
            }
            else -> SetupUiState(Phase.ENROLLED, detail = e.vin)
        }
    }

    /**
     * One-time enrollment via the companion phone app over the Wear Data Layer.
     * The watch generates its keypair and sends only the public key; the phone
     * performs the Rivian cloud login + EnrollPhone and returns the VAS IDs.
     */
    fun startEnrollment() {
        if (enrollJob?.isActive == true || checkJob?.isActive == true) {
            logi("startEnrollment: already in progress — ignoring")
            return
        }
        // From "Set up": open the Play Store if the companion is missing. Re-checks on the
        // get-the-phone-app screen (coming back to the app) don't open it again.
        val fromSetup = _state.value.phase != Phase.NEEDS_COMPANION
        if (fromSetup) _state.value = SetupUiState(Phase.LOADING, detail = "Checking your phone…")
        logi("startEnrollment: checking for the companion (fromSetup=$fromSetup)")
        checkJob = viewModelScope.launch {
            if (companionMissing()) {
                logi("startEnrollment: companion not installed on the phone — not sending a request")
                showNeedsCompanion(opened = null)
                if (fromSetup) openCompanionInPlayStore()
            } else {
                sendEnrollmentRequest(withoutCapability = false)
            }
        }
    }

    /**
     * A connected phone with no companion capability. Capability sync can lag (fresh pairing,
     * sideload, cloud relay), so a first "missing" is checked once more before believing it. No
     * phone, or a failed query, is not "missing": enrollment goes ahead and reports what's wrong.
     */
    private suspend fun companionMissing(): Boolean {
        if (companionInstall.status() != CompanionStatus.NOT_INSTALLED) return false
        delay(CAPABILITY_RECHECK_MS)
        return companionInstall.status() == CompanionStatus.NOT_INSTALLED
    }

    /** "It's installed" on the get-the-phone-app screen: the capability can lag a fresh install, so send regardless. */
    fun startEnrollmentAnyway() {
        checkJob?.cancel()
        sendEnrollmentRequest(withoutCapability = true)
    }

    /** Open the companion's Play Store listing on the phone (automatically, or the button on the get-the-phone-app screen). */
    fun openCompanionInPlayStore() {
        if (openJob?.isActive == true) return
        openJob = viewModelScope.launch {
            val opened = companionInstall.openPlayStoreOnPhone()
            // Setup may have moved on meanwhile (the companion showed up): don't pull it back.
            if (_state.value.phase == Phase.NEEDS_COMPANION) showNeedsCompanion(opened)
        }
    }

    private fun showNeedsCompanion(opened: Boolean?) {
        val detail = when (opened) {
            true -> "Install wearvian from the Play Store on your phone, then open it."
            false -> "Couldn't open the Play Store on your phone. Install wearvian from it yourself."
            null -> _state.value.detail.takeIf { _state.value.phase == Phase.NEEDS_COMPANION }
        }
        _state.value = SetupUiState(Phase.NEEDS_COMPANION, detail = detail)
    }

    /** Send the enrollment request to the companion and wait for its answer. */
    private fun sendEnrollmentRequest(withoutCapability: Boolean) {
        if (enrollJob?.isActive == true) {
            logi("sendEnrollmentRequest: already in progress — ignoring")
            return
        }
        logi("sendEnrollmentRequest: begin (withoutCapability=$withoutCapability)")
        sentWithoutCapability = withoutCapability
        enrollJob = viewModelScope.launch {
            try {
                _state.value = SetupUiState(
                    Phase.AWAITING_COMPANION,
                    detail = "Open wearvian companion on your phone and sign in to Rivian…",
                )
                val publicKeyHex = keyManager.ensureKey()
                logi("startEnrollment: public key ready (len=${publicKeyHex.length}); contacting companion")
                val result = companion.requestEnrollment(publicKeyHex, deviceName = DeviceName.read(getApplication()))
                if (!result.isOk) error(result.error ?: "Enrollment failed")
                saveEnrollment(result)
            } catch (t: Throwable) {
                // Leaving the screen cancels us; the phone's stored result is picked up next time.
                if (t is CancellationException && t !is TimeoutCancellationException) throw t
                loge("startEnrollment failed", t)
                val detail = if (t is TimeoutCancellationException) {
                    "The phone didn't answer in time. If you finish signing in on the phone, " +
                        "open wearvian again to pick up the result."
                } else {
                    t.message ?: "Enrollment failed"
                }
                _state.value = SetupUiState(Phase.ERROR, detail = detail)
            }
        }
    }

    override fun onCleared() {
        runCatching { Wearable.getCapabilityClient(getApplication()).removeListener(companionListener) }
    }

    /**
     * Not enrolled: apply a result the companion stored for one of our earlier requests while we
     * weren't listening (timed out, left the screen, app killed). Silent when there is none.
     */
    private fun pickUpStoredResult() {
        if (enrollJob?.isActive == true) return
        enrollJob = viewModelScope.launch {
            val result = companion.findStoredResult() ?: return@launch
            if (store.load() != null) return@launch
            logi("pickUpStoredResult: applying stored result")
            runCatching { saveEnrollment(result) }
                .onFailure { loge("pickUpStoredResult failed", it) }
        }
    }

    /** Persist an ok [result] (first vehicle), then let the phone drop its stored copy. */
    private suspend fun saveEnrollment(result: EnrollmentContract.Result) {
        val vehicle = result.vehicles.firstOrNull()
            ?: error("No vehicles on this Rivian account")
        logi("saveEnrollment: vehicles=${result.vehicles.size} asWatch=${result.asWatch}")
        store.save(
            Enrollment(
                userId = result.userId,
                vehicleId = vehicle.vehicleId,
                vin = vehicle.vin,
                vasVehicleId = vehicle.vasVehicleId,
                vehiclePublicKey = vehicle.vehiclePublicKey,
                vasPhoneId = vehicle.vasPhoneId,
                identityId = vehicle.identityId,
                asWatch = result.asWatch,
                bonded = false,
            ),
        )
        _state.value = SetupUiState(Phase.ENROLLED, detail = vehicle.vin)
        logi("saveEnrollment: stored enrollment; phase=ENROLLED")
        companion.acknowledge(result.requestId)
    }

    /** Local BLE pairing + bonding. Requires BLE permissions to be granted first. */
    fun startPairing() {
        val enrollment = store.load() ?: run {
            logi("startPairing: not enrolled -> NEEDS_SETUP")
            _state.value = SetupUiState(Phase.NEEDS_SETUP); return
        }
        logi("startPairing: begin for vin=${enrollment.vin}")
        viewModelScope.launch {
            val pm = PairingManager(getApplication(), keyManager)
            _state.value = SetupUiState(Phase.PAIRING, detail = "Starting…")
            pm.pair(enrollment) { progress ->
                logi("pairing progress: $progress")
                _state.value = SetupUiState(Phase.PAIRING, detail = progress.toString())
            }.onSuccess {
                logi("startPairing: bonded; starting presence service")
                store.setBonded(true)
                settings.keyArmed = true
                TileRefresher.refresh(getApplication()) // the tile leaves its setup state
                PresenceService.start(getApplication())
                _state.value = SetupUiState(
                    Phase.BONDED,
                    presenceRunning = true,
                    keyArmed = true,
                    deviceSecure = isDeviceSecure(),
                    isTruck = VehicleModel.fromVin(enrollment.vin).isTruck || settings.forceR1t,
                    forceR1t = settings.forceR1t,
                    asWatch = enrollment.asWatch,
                    forceWatch = DebugOverrides.forceWatch,
                )
            }.onFailure {
                loge("startPairing failed", it)
                _state.value = SetupUiState(Phase.ERROR, detail = it.message ?: "Pairing failed")
            }
        }
    }

    /** The Pair tap's Bluetooth permission request was declined: say why pairing didn't start. */
    fun pairingPermissionDenied() {
        logw("startPairing: Bluetooth permission not granted")
        _state.value = SetupUiState(Phase.ERROR, detail = "Allow Nearby devices (Bluetooth) to pair with your vehicle.")
    }

    /**
     * Send an authenticated active-entry command (e.g. lock/unlock) over BLE. The command code is
     * held in [SetupUiState.inFlight] until [CommandDispatcher] reports the outcome (live-session
     * frame written / dropped, or the one-shot finished), so the button throbs for the real send.
     * Duplicate taps while in flight are ignored. A failure buzzes + toasts ([CommandFeedback]).
     * Every path is time-bounded, so the code always clears.
     */
    fun sendCommand(commandCode: Int, label: String) {
        val enrollment = store.load() ?: run { logw("sendCommand: not enrolled"); return }
        if (commandCode in _state.value.inFlight) {
            logi("sendCommand: $label already in flight — ignoring"); return
        }
        logi("sendCommand: $label (0x%04x)".format(commandCode))
        _state.value = _state.value.copy(inFlight = _state.value.inFlight + commandCode)
        viewModelScope.launch {
            try {
                val startedMs = SystemClock.elapsedRealtime()
                val outcome = CommandDispatcher.send(getApplication(), enrollment, keyManager, commandCode, label)
                if (outcome is CommandOutcome.Failed) {
                    CommandFeedback.failed(getApplication(), label, outcome.failure)
                } else {
                    // A live-session send lands in ~300 ms; hold the throb briefly so the tap reads.
                    val elapsed = SystemClock.elapsedRealtime() - startedMs
                    if (elapsed < COMMAND_MIN_INFLIGHT_MS) delay(COMMAND_MIN_INFLIGHT_MS - elapsed)
                }
            } finally {
                _state.value = _state.value.copy(inFlight = _state.value.inFlight - commandCode)
            }
        }
    }

    fun setPresence(on: Boolean) {
        logi("setPresence: $on")
        settings.keyArmed = on // arm/disarm intent — survives auto power-save going passive
        // start() on a passive service wakes it to active (PresenceService.onStartCommand); the
        // passive flow collector then clears presencePassive.
        // A refused start (Bluetooth permission missing, background start blocked) leaves the key armed
        // but not running — shown as "Key passive", as after a kill — rather than a false "Key active".
        val started = if (on) PresenceService.start(getApplication()) else { PresenceService.stop(getApplication()); false }
        _state.value = _state.value.copy(presenceRunning = started, keyArmed = on)
    }

    /** True iff the watch has a secure lock (PIN/pattern/password) — required for the
     *  remove-from-wrist anti-theft gating to actually engage. */
    private fun isDeviceSecure(): Boolean =
        getApplication<Application>().getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    /**
     * Manually drop to passive now (settings button). Arms the key + enables power-save, then tells
     * the running service to go passive immediately — or starts it straight into passive if it
     * wasn't running. The live passive flow flips the UI to "Key passive".
     */
    fun startPassive() {
        store.load() ?: return
        logi("startPassive: manual")
        settings.keyArmed = true
        PresenceService.goPassiveNow(getApplication())
        _state.value = _state.value.copy(keyArmed = true)
    }

    /**
     * Debug-only: force the UI into R1T (truck) mode regardless of the enrolled VIN, so the tailgate
     * UI can be tested on a non-R1T vehicle. Persisted; takes effect immediately in the UI (and on
     * the tile, which reads the flag directly).
     */
    fun setForceR1t(on: Boolean) {
        logi("setForceR1t: $on")
        settings.forceR1t = on
        val vinTruck = store.load()?.let { VehicleModel.fromVin(it.vin).isTruck } ?: false
        _state.value = _state.value.copy(forceR1t = on, isTruck = vinTruck || on)
    }

    /**
     * Debug-only TRANSIENT override (Force WaaK): force watch-key behavior (burst presence, no passive
     * lock/unlock) regardless of the enrolled `asWatch`. In-memory only ([DebugOverrides]) — NOT
     * persisted, so it's gone on app restart. Restarts presence so PresenceService re-reads the mode.
     */
    fun setForceWatch(on: Boolean) {
        logi("setForceWatch: $on (transient override — not persisted)")
        DebugOverrides.forceWatch = on
        _state.value = _state.value.copy(forceWatch = on)
        if (settings.keyArmed) {
            PresenceService.stop(getApplication())
            PresenceService.start(getApplication())
        }
    }

    /**
     * Clears the local enrollment/pairing cache and stops presence, but **keeps the
     * watch's non-exportable Keystore key**. Re-enrolling then reuses the same public
     * key — which the vehicle already trusts — so this never forces a re-key (and
     * never requires deleting/re-adding the key on the vehicle). Use [wipeIdentity]
     * for the rare, deliberate full reset.
     */
    fun reset() {
        logi("reset: clearing enrollment cache + stopping presence (KEEPING Keystore key)")
        settings.keyArmed = false
        PresenceService.stop(getApplication())
        enrollJob?.cancel()
        checkJob?.cancel()
        openJob?.cancel()
        companion.forgetOutstanding()
        store.clear()
        SharedSecretCache.clear()
        clearVehicleState()
        _state.value = SetupUiState(Phase.NEEDS_SETUP)
    }

    /**
     * Forget everything learned about the old vehicle alongside the enrollment: its BLE addresses
     * (else the proximity wake keeps filtering on them), last telemetry (else the complications keep
     * showing its SoC/range), the persisted passive-idle sub-state, and the in-memory status. Runs
     * after [PresenceService.stop], whose onDestroy is posted to this (main) thread and so runs later;
     * its VehicleStatus.clear() is a no-op on the blank state.
     */
    private fun clearVehicleState() {
        val app = getApplication<Application>()
        VehicleAddressStore(app).clear()
        TelemetryStore(app).clear()
        settings.passiveIdle = false
        settings.passiveSeenDeparture = false
        VehicleStatus.reset()
        ComplicationRefresher.refresh(app)
        TileRefresher.refresh(app)
    }

    /**
     * Destructive: also deletes the non-exportable Keystore key, forcing generation
     * of a brand-new key and a full re-enrollment (the old phone key must be removed
     * on the vehicle). Not wired to a casual button — only call behind explicit
     * confirmation.
     */
    fun wipeIdentity() {
        logw("wipeIdentity: deleting Keystore key + enrollment — full re-key + re-enroll required")
        settings.keyArmed = false
        PresenceService.stop(getApplication())
        enrollJob?.cancel()
        checkJob?.cancel()
        openJob?.cancel()
        companion.forgetOutstanding() // a late result would name the deleted key
        store.clear()
        clearVehicleState()
        keyManager.deleteKey()
        SharedSecretCache.clear() // after the delete, so a racing computation can't keep the old key's secret
        _state.value = SetupUiState(Phase.NEEDS_SETUP)
    }
}
