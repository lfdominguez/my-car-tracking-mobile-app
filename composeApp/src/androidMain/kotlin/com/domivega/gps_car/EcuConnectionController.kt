package com.domivega.gps_car

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.domivega.gps_car.obd.EcuTrackingAction
import com.domivega.gps_car.obd.EcuTrackingGate
import com.domivega.gps_car.obd.ObdBleManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Observes native OBD ECU connection status and automatically starts/stops
 * ForegroundTrackingService accordingly.
 *
 * Start is immediate on vehicle-on proof. Stop waits for a sustained off grace
 * so transient UDS/ELM blips do not split one drive into multiple trips.
 *
 * Reconcile is **level-based**: if tracking is active while the vehicle is already off
 * (manual start, sticky resume, missed edge), grace still arms and eventually shuts down.
 */
object EcuConnectionController {
    private const val TAG = "EcuCtl"
    private const val RECONCILE_POLL_MS = 5_000L

    @Volatile private var initialized = false
    private lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val evaluateMutex = Mutex()

    @Volatile
    private var disconnectStartedAtMs: Long? = null
    private var disconnectGraceMs: Long = EcuTrackingGate.DEFAULT_STOP_GRACE_MS

    /** Set when a person ends the trip; blocks auto-start until the vehicle is parked. */
    @Volatile private var manualStopLatched = false
    private var manualStopOffSinceMs: Long? = null

    /** A person ended the trip (notification, car screen): end it and don't auto-restart it. */
    fun stopTripByUser(context: Context) {
        manualStopOffSinceMs = null
        manualStopLatched = true
        context.startForegroundServiceCompat(ForegroundTrackingService.ACTION_STOP)
    }

    /** A person started a trip: auto start/stop return to normal duty. */
    fun startTripByUser(context: Context) {
        manualStopLatched = false
        context.startForegroundServiceCompat(ForegroundTrackingService.ACTION_START)
    }

    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == ForegroundTrackingService.KEY_TRACKING_ID) {
                scope.launch { reconcile(reason = "tracking_prefs") }
            }
        }

    fun initialize(context: Context) {
        if (initialized) return

        synchronized(this) {
            if (initialized) return

            appContext = context.applicationContext
            initialized = true

            val prefs = trackingPrefs()
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)

            startCollecting()
            startReconcileLoop()
            scope.launch { reconcile(reason = "init") }
        }
    }

    private fun trackingPrefs(): SharedPreferences =
        appContext.getSharedPreferences("tracking_prefs", Context.MODE_PRIVATE)

    private fun isTrackingActive(): Boolean =
        trackingPrefs().getString(ForegroundTrackingService.KEY_TRACKING_ID, null) != null

    private fun startCollecting() {
        scope.launch {
            ObdBleManager.vehicleOn.collectLatest {
                reconcile(reason = "vehicle_on")
            }
        }
        scope.launch {
            ObdBleManager.ecuConnected.collectLatest {
                reconcile(reason = "ecu_link")
            }
        }
    }

    private fun startReconcileLoop() {
        // Backup when prefs listener misses a write or process resumes mid-trip.
        scope.launch {
            while (isActive) {
                delay(RECONCILE_POLL_MS)
                reconcile(reason = "poll")
            }
        }
    }

    private suspend fun reconcile(reason: String) {
        evaluateMutex.withLock {
            ObdBleManager.refreshVehicleOn()
            val (on, moving) = ObdBleManager.vehicleOnAndMoving()
            val tracking = isTrackingActive()
            if (manualStopLatched) {
                val (held, offSince) = EcuTrackingGate.manualStopLatch(
                    vehicleOn = on,
                    offSinceMs = manualStopOffSinceMs,
                    nowMs = System.currentTimeMillis(),
                )
                manualStopOffSinceMs = offSince
                if (!held) {
                    manualStopLatched = false
                    Log.i(TAG, "vehicle parked since manual stop → auto-start re-armed ($reason)")
                }
            }
            val priorGrace = disconnectStartedAtMs
            // Fixed when the timer arms, so a later speed decode cannot shorten it mid-dropout.
            val graceMs = if (priorGrace == null) EcuTrackingGate.graceFor(moving) else disconnectGraceMs
            disconnectGraceMs = graceMs
            val decision = EcuTrackingGate.evaluate(
                vehicleOn = on,
                isTracking = tracking,
                disconnectStartedAtMs = priorGrace,
                nowMs = System.currentTimeMillis(),
                graceMs = graceMs,
            )
            disconnectStartedAtMs = decision.disconnectStartedAtMs

            if (decision.disconnectStartedAtMs != null &&
                priorGrace == null &&
                decision.action == EcuTrackingAction.None
            ) {
                Log.i(
                    TAG,
                    "vehicle off while tracking — grace " +
                        "${graceMs / 1000}s before stop ($reason)",
                )
            }

            when (decision.action) {
                EcuTrackingAction.EnsureStart -> {
                    // Poll backup must not spam START every 5s while already tracking.
                    // Still assert START on vehicle-on edges / init / prefs to recover WAITING+prefs.
                    if (tracking && reason == "poll") return@withLock
                    // The person stopped this drive; restarting it would undo their tap.
                    if (manualStopLatched) return@withLock
                    Log.i(
                        TAG,
                        "vehicle on → ensure tracking service START " +
                            "(wasTracking=$tracking reason=$reason)",
                    )
                    appContext.startForegroundServiceCompat(ForegroundTrackingService.ACTION_START)
                }
                EcuTrackingAction.EndTrip -> {
                    // Re-check: a new proof may have landed during evaluate.
                    // Do not require ecuConnected==false — voltage can stay alive after ICE.
                    // STOP ends the trip but keeps WAITING + permanent notification
                    // so idle OBD reconnect stays alive without opening the app.
                    if (!ObdBleManager.vehicleOn.value && isTrackingActive()) {
                        Log.i(TAG, "no vehicle-on proof past grace → end trip, stay paused ($reason)")
                        appContext.startForegroundServiceCompat(
                            ForegroundTrackingService.ACTION_STOP,
                        )
                    }
                    // Let the dongle sleep; idle reconnect backs off while parked.
                    ObdBleManager.releaseAdapterForParkedSleep()
                }
                EcuTrackingAction.None -> Unit
            }
        }
    }
}
