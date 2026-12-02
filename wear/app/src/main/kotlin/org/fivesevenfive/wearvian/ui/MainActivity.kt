package org.fivesevenfive.wearvian.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.wear.ambient.AmbientLifecycleObserver
import androidx.wear.compose.foundation.SwipeToDismissValue
import androidx.wear.compose.foundation.rememberSwipeToDismissBoxState
import androidx.wear.compose.material.SwipeToDismissBox
import org.fivesevenfive.wearvian.BuildConfig
import org.fivesevenfive.wearvian.tile.TileRefresher
import org.fivesevenfive.wearvian.util.AppForeground
import org.fivesevenfive.wearvian.util.BlePermissions
import org.fivesevenfive.wearvian.util.logi

class MainActivity : ComponentActivity() {

    private val requiredPermissions = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            logi("permissions result: $grants")
            // Pairing needs SCAN + CONNECT, so a Pair tap waits for this answer instead of racing it.
            if (pairAfterPermissions) {
                pairAfterPermissions = false
                if (BlePermissions.granted(this, grants)) vm.startPairing() else vm.pairingPermissionDenied()
            }
        }

    /** Activity-scoped; also used by the Compose tree in setContent. */
    private val vm: SetupViewModel by viewModels()

    /** Set by a Pair tap that had to ask for Bluetooth permission first; consumed by the result. */
    private var pairAfterPermissions = false

    private fun pairWhenPermitted() {
        if (BlePermissions.granted(this)) {
            vm.startPairing()
        } else {
            pairAfterPermissions = true
            permissionLauncher.launch(requiredPermissions)
        }
    }

    /** Set when launched from the tile's key control; consumed once we reach BONDED. */
    private val activateKeyRequest = mutableStateOf(false)

    /** Ambient (always-on) UI state — drives the custom low-fidelity idle screen. */
    private data class AmbientUi(
        val active: Boolean = false,
        val burnIn: Boolean = false,
        val lowBit: Boolean = false,
        val tick: Int = 0,
    )
    private val ambientUi = mutableStateOf(AmbientUi())

    /**
     * Absolute deadline (elapsedRealtime) for returning to the watch face; 0 = unset. Set ONCE when
     * ambient is first entered and deliberately NOT reset by vehicle updates or by transient
     * ambient re-entry (a wrist glance while driving) — otherwise the timeout would keep resetting
     * and never fire. A genuine touch (see [dispatchTouchEvent]) clears it so real use restarts it.
     */
    private var ambientDeadline = 0L
    private val ambientExit = Runnable { if (!isFinishing) finish() }

    /** Post [ambientExit] for the time remaining until [ambientDeadline] (armed on first entry). */
    private fun armAmbientTimeout() {
        if (ambientDeadline == 0L) ambientDeadline = SystemClock.elapsedRealtime() + AMBIENT_TIMEOUT_MS
        val remaining = (ambientDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        window.decorView.removeCallbacks(ambientExit)
        window.decorView.postDelayed(ambientExit, remaining)
    }

    private val ambientObserver by lazy {
        AmbientLifecycleObserver(this, object : AmbientLifecycleObserver.AmbientLifecycleCallback {
            override fun onEnterAmbient(details: AmbientLifecycleObserver.AmbientDetails) {
                ambientUi.value = AmbientUi(
                    active = true,
                    burnIn = details.burnInProtectionRequired,
                    lowBit = details.deviceHasLowBitAmbient,
                )
                armAmbientTimeout()
            }

            override fun onUpdateAmbient() {
                // ~once/minute: bump the tick so the clock refreshes and the burn-in offset shifts.
                ambientUi.value = ambientUi.value.copy(tick = ambientUi.value.tick + 1)
                // Backstop for the postDelayed timer, whose uptime clock can stall while dozing (e.g.
                // driving-doze): the ~1/min ambient update fires regardless, so check the wall-clock
                // deadline here too.
                if (ambientDeadline != 0L && SystemClock.elapsedRealtime() >= ambientDeadline && !isFinishing) finish()
            }

            override fun onExitAmbient() {
                // Wrist glance → interactive. Stop the pending finish, but KEEP the deadline so
                // repeated glances while driving can't push the return-to-watch-face out forever.
                ambientUi.value = ambientUi.value.copy(active = false)
                window.decorView.removeCallbacks(ambientExit)
            }
        })
    }

    /**
     * Palm-over-screen is the Wear gesture to force ambient; its large contact patch otherwise lands
     * as a tap and can toggle the key. Swallow those (big touch size / many pointers) so they don't
     * reach the UI. A genuine finger touch clears [ambientDeadline] so real use restarts the idle
     * return-to-watch-face timer.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.getSize() >= PALM_TOUCH_SIZE || ev.pointerCount > 2) return true
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) ambientDeadline = 0L
        return super.dispatchTouchEvent(ev)
    }

    // Foreground flag gates tile refreshes (the tile is hidden behind the app while it's up).
    override fun onStart() {
        super.onStart()
        AppForeground.inForeground = true
    }

    override fun onStop() {
        super.onStop()
        AppForeground.inForeground = false
        TileRefresher.flushPending(this) // a status change while foreground was skipped
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_ACTIVATE_KEY, false)) activateKeyRequest.value = true
        // Consume it so a later config-change/recreate can't re-trigger activation.
        intent.removeExtra(EXTRA_ACTIVATE_KEY)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logi("MainActivity: onCreate; requesting permissions")
        lifecycle.addObserver(ambientObserver)
        permissionLauncher.launch(requiredPermissions)
        activateKeyRequest.value = intent?.getBooleanExtra(EXTRA_ACTIVATE_KEY, false) == true
        intent?.removeExtra(EXTRA_ACTIVATE_KEY) // consume — don't re-activate on recreate

        setContent {
            val state by vm.state
            // The tile's key control launches us with EXTRA_ACTIVATE_KEY to also start
            // the mobile key. Activate once we're bonded (setPresence is idempotent). A running but
            // passive key counts as not active: starting it again wakes it out of passive.
            val activate by activateKeyRequest
            LaunchedEffect(activate, state.phase) {
                if (activate && state.phase == Phase.BONDED) {
                    if (!state.presenceRunning || state.presencePassive) vm.setPresence(true)
                    activateKeyRequest.value = false
                }
            }
            // Keep the screen on through the setup/pairing/companion dance so it
            // can't sleep mid-flow; allow it to sleep once bonded or on error.
            LaunchedEffect(state.phase) {
                val keepAwake = state.phase in setOf(
                    Phase.LOADING,
                    Phase.NEEDS_SETUP,
                    Phase.NEEDS_COMPANION,
                    Phase.AWAITING_COMPANION,
                    Phase.ENROLLED,
                    Phase.PAIRING,
                )
                if (keepAwake) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            // Swipe left → BLE debug console; native Wear swipe-right → back. Gated on
            // BuildConfig.DEBUG_CONSOLE (a compile-time constant), so the public release carries
            // neither the gesture nor DebugScreen — R8 strips the dead branches rather than the
            // app merely hiding a surface that is still shipped.
            var showDebug by remember { mutableStateOf(false) }
            val ambient by ambientUi
            val debugSwipe = if (BuildConfig.DEBUG_CONSOLE) {
                Modifier.pointerInput(Unit) {
                    var dx = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { dx = 0f },
                        onDragEnd = { if (dx < -60f) showDebug = true },
                    ) { _, amount -> dx += amount }
                }
            } else {
                Modifier
            }
            Box(Modifier.fillMaxSize()) {
                if (BuildConfig.DEBUG_CONSOLE && showDebug) {
                    val dismiss = rememberSwipeToDismissBoxState()
                    LaunchedEffect(dismiss.currentValue) {
                        if (dismiss.currentValue == SwipeToDismissValue.Dismissed) {
                            showDebug = false
                            dismiss.snapTo(SwipeToDismissValue.Default)
                        }
                    }
                    SwipeToDismissBox(state = dismiss) { isBackground ->
                        Box(Modifier.fillMaxSize().background(Color.Black)) {
                            if (!isBackground) DebugScreen()
                        }
                    }
                } else {
                    Box(modifier = Modifier.fillMaxSize().then(debugSwipe)) {
                        WearvianApp(
                            state = state,
                            onRefresh = vm::refresh,
                            onSetup = vm::startEnrollment,
                            onOpenPlayStore = vm::openCompanionInPlayStore,
                            onSetupAnyway = vm::startEnrollmentAnyway,
                            onPair = ::pairWhenPermitted,
                            onTogglePresence = vm::setPresence,
                            onCommand = vm::sendCommand,
                            onStartPassive = vm::startPassive,
                            onForceR1tChange = vm::setForceR1t,
                            onForceWatchChange = vm::setForceWatch,
                            onReset = vm::reset,
                        )
                    }
                }
                // Custom always-on idle screen: an opaque low-fidelity overlay while the system is in
                // ambient. The interactive tree stays composed underneath and resumes on exit.
                if (ambient.active) {
                    AmbientScreen(
                        burnInProtection = ambient.burnIn,
                        lowBit = ambient.lowBit,
                        tick = ambient.tick,
                        onCommand = vm::sendCommand,
                    )
                }
            }
        }
    }

    companion object {
        /** Boolean intent extra: when true (set by the tile's key control), activate the mobile key on launch. */
        const val EXTRA_ACTIVATE_KEY = "org.fivesevenfive.wearvian.ACTIVATE_KEY"

        /** How long to hold the custom ambient idle screen before returning to the watch face
         *  (same whether parked or driving). */
        private const val AMBIENT_TIMEOUT_MS = 10 * 60_000L

        /** MotionEvent.getSize() at/above which a touch is treated as a palm (force-ambient gesture)
         *  and rejected, rather than a fingertip tap. Normalized 0..1; a fingertip is well under this. */
        private const val PALM_TOUCH_SIZE = 0.5f
    }
}
