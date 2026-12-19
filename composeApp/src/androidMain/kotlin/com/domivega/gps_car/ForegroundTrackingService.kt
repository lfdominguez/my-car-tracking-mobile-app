package com.domivega.gps_car

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import androidx.core.content.edit
import com.domivega.gps_car.data.queue.LocalTrackingIds
import com.domivega.gps_car.data.queue.SampleQueueRepository
import com.domivega.gps_car.data.queue.SampleQueueUploader
import com.domivega.gps_car.data.queue.SampleUploadScheduler
import com.domivega.gps_car.data.queue.UploadFailureClassifier
import com.domivega.gps_car.data.queue.UploadFailureKind
import com.domivega.gps_car.data.queue.UploadPauseReason
import com.domivega.gps_car.data.queue.UploadPauseStore
import com.domivega.gps_car.data.queue.pauseReason
import com.domivega.gps_car.network.ApiClient
import com.domivega.gps_car.network.Sample
import com.domivega.gps_car.network.SampleFieldFilter
import com.domivega.gps_car.motion.MotionMath
import com.domivega.gps_car.motion.MotionWindow
import com.domivega.gps_car.obd.EcuTrackingGate
import com.domivega.gps_car.obd.FuelLevelReading
import com.domivega.gps_car.obd.HvBatteryReading
import com.domivega.gps_car.car.CockpitPresenter
import com.domivega.gps_car.car.liveTrip
import com.domivega.gps_car.fuel.FuelClass
import com.domivega.gps_car.obd.ObdBleManager
import com.domivega.gps_car.obd.ObdDebugLog
import com.domivega.gps_car.obd.TelemetrySpikeFilter
import com.domivega.gps_car.obd.OdometerReading
import com.domivega.gps_car.obd.TripLogStore
import com.domivega.gps_car.settings.AppSettings
import androidx.core.net.toUri
import com.domivega.gps_car.gps.FilteredPosition
import com.domivega.gps_car.gps.GpsFixFreshness
import com.domivega.gps_car.gps.GpsLocator
import com.domivega.gps_car.gps.GpsRecordingGate
import com.domivega.gps_car.gps.SampleRecordingGate
import com.domivega.gps_car.gps.SampleTickDecision
import com.domivega.gps_car.gps.StationaryPositionFilter
import com.domivega.gps_car.models.data.LocationData
import com.domivega.gps_car.objects.GpsDataSource

private enum class TrackingState {
    WAITING,
    TRACKING
}

/**
 * Foreground service that records a telemetry sample every second and queues it for upload.
 *
 * Sampling is driven by its own fixed 1 Hz clock rather than by location callbacks:
 * engine data is what a trip is really made of, so it keeps flowing through tunnels,
 * garages, cold starts and disabled location providers. GPS is attached to a sample
 * only when a fresh, accurate fix backs it up.
 */
class ForegroundTrackingService : Service(), SensorEventListener {
    private val serviceScope = CoroutineScope(Dispatchers.Main)
    private lateinit var gpsLocator: GpsLocator
    private lateinit var sensorManager: SensorManager
    /** Latest device→world rotation, used to make acceleration orientation-independent. */
    private var rotationMatrix: FloatArray? = null
    /** Folds the ~50 Hz sensor stream into one aggregate per 1 Hz sample. */
    private val motionWindow = MotionWindow()
    /** Guards [motionWindow] and [rotationMatrix]: the sensor callback runs on its own
     *  thread while the sample clock drains from the IO dispatcher. */
    private val motionLock = Any()
    // Keep most recent GPS location to pair with acceleration-triggered events
    private var lastLocation: Location? = null
    private var trackingId: String? = null
    private lateinit var prefs: SharedPreferences
    private lateinit var appSettings: AppSettings
    private lateinit var repo: TrackingRepository
    private lateinit var queueRepo: SampleQueueRepository
    private lateinit var uploader: SampleQueueUploader

    /** Fixed 1 Hz sampling loop; independent of GPS callbacks and of the OBD poll rate. */
    private var sampleClockJob: Job? = null
    /** Held while TRACKING so the sample clock keeps ticking with the screen off. */
    private var sampleClockWakeLock: PowerManager.WakeLock? = null

    private val isStartingSession = AtomicBoolean(false)

    /**
     * The bind runs beside the sample clock. Its queue rewrite + id flip and the clock's
     * enqueue share this lock, so a sample is never queued under a local id that was
     * just rewritten away.
     */
    private val sessionIdLock = Mutex()
    private var lastSessionStartAttempt = 0L
    /** Bumped on Stop (and Start) so late GPS/bind coroutines cannot recreate a session. */
    private val collectionEpoch = AtomicLong(0L)
    /** Invalidates an in-flight shutdown flush so a later START does not get stopSelf(). */
    private val shutdownEpoch = AtomicLong(0L)
    private val shuttingDown = AtomicBoolean(false)

    private var currentState: TrackingState = TrackingState.WAITING
    /** Wall clock when the current tracking trip started; 0 if no trip is active. */
    private var tripStartedAtMs: Long = 0L

    // Tweakable thresholds (conservative defaults)
    private val maxAccurancyMetters = 15.0        // require reasonably accurate GNSS
    private val stationaryFilter = StationaryPositionFilter()
    private val spikeFilter = TelemetrySpikeFilter()
    /** Wall clock when OBD speed first became exactly 0.0; cleared when moving or unknown. */
    private var speedZeroSinceMs: Long? = null

    /**
     * Token of this trip's opt-in fault-code read ([ObdBleManager.requestTripStartFaultCodes]).
     * Cleared once the result rides on a sample, or when the trip ends.
     */
    @Volatile
    private var tripFaultCodeToken: Long? = null


    override fun onCreate() {
        super.onCreate()

        gpsLocator = GpsLocator(this)
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        prefs = getSharedPreferences("tracking_prefs", MODE_PRIVATE)
        appSettings = AppSettings(this)
        val api = ApiClient(appSettings)
        repo = TrackingRepository(api)
        queueRepo = SampleQueueRepository(this)
        uploader = SampleQueueUploader(this, api)
        // Start while service is alive (including WAITING) so leftover queue can drain.
        uploader.start(serviceScope)

        createNotificationChannel()
        createAlertNotificationChannel()

        // Retry any /stop that failed after a previous local stop.
        serviceScope.launch(Dispatchers.IO) {
            flushPendingStop()
        }
    }

    @RequiresPermission(allOf = [Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION])
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "Service received action: ${intent?.action}")

        when (intent?.action) {
            ACTION_START_WAITING -> startWaiting()
            ACTION_START -> startTracking()
            ACTION_STOP -> stopTracking()
            ACTION_SHUTDOWN -> {
                shutdownService()
                return START_NOT_STICKY
            }
            else -> {
                // Sticky restart (null intent) or unknown action:
                // resume TRACKING if a session id is still in prefs.
                if (prefs.getString(KEY_TRACKING_ID, null) != null) {
                    startTracking()
                } else {
                    startWaiting()
                    serviceScope.launch(Dispatchers.IO) { flushPendingStop() }
                }
            }
        }
        return START_STICKY
    }

    private fun startWaiting() {
        Log.d(TAG, "Entering waiting state")
        cancelPendingShutdown()
        currentState = TrackingState.WAITING
        startForeground(NOTIF_ID, buildNotification(getString(R.string.notif_paused), TrackingState.WAITING))
        maybeSuggestDisableBatteryOptimization()
    }

    /**
     * Bind a local session id to a server tracking_id via `/start`, then rewrite queued samples.
     * Safe to call while already holding a `local:` id — does nothing once uploadable.
     * Never creates a new local id (Start owns that); aborts if Stop ran mid-flight.
     */
    private suspend fun tryBindServerSession(epochAtStart: Long = collectionEpoch.get()) {
        if (currentState != TrackingState.TRACKING) return
        if (epochAtStart != collectionEpoch.get()) return
        // Do not open a server trip until the vehicle is on. GPS-only /
        // failed OBD idle reconnect must not create ghost tracks on the backend.
        if (!EcuTrackingGate.shouldBindServerSession(ObdBleManager.vehicleOn.value)) return

        val current = trackingId ?: prefs.getString(KEY_TRACKING_ID, null) ?: return
        if (LocalTrackingIds.isUploadable(current)) return
        if (isStartingSession.get()) return
        // Revoked token: /start can only fail. Samples stay local until a new token is saved.
        if (UploadPauseStore.get(this) == UploadPauseReason.DeviceUnauthorized) return

        val now = System.currentTimeMillis()
        if (now - lastSessionStartAttempt < 10_000) return

        if (!isStartingSession.compareAndSet(false, true)) return

        try {
            if (currentState != TrackingState.TRACKING || epochAtStart != collectionEpoch.get()) return
            lastSessionStartAttempt = System.currentTimeMillis()
            val localId = trackingId ?: prefs.getString(KEY_TRACKING_ID, null) ?: return
            Log.d(TAG, "Binding server session for localId=$localId")
            val startToken = appSettings.apiToken
            val startedAtMs = TrackingCollectionGate.sessionStartMs(
                oldestQueuedMs = runCatching { queueRepo.oldestRecordedAt(localId) }.getOrNull(),
                tripStartedAtMs = tripStartedAtMs,
                nowMs = System.currentTimeMillis(),
            )
            val startResult = repo.notifyStart(startedAtMs)
            startResult.exceptionOrNull()?.let { error ->
                val kind = UploadFailureClassifier.classify(error.message ?: error.toString())
                kind.pauseReason()?.let { reason ->
                    Log.w(TAG, "/start refused ($kind) — pausing uploads")
                    UploadPauseStore.pause(this, reason, startToken)
                }
            }
            val serverId = startResult.getOrNull()
            // Re-check after network: Stop must not leave a fresh tracking_id in prefs.
            if (!TrackingCollectionGate.shouldCommitBoundSession(
                    epochAtStart = epochAtStart,
                    currentEpoch = collectionEpoch.get(),
                    isTracking = currentState == TrackingState.TRACKING,
                    serverId = serverId,
                    isUploadable = LocalTrackingIds::isUploadable,
                )
            ) {
                Log.d(TAG, "Discarding server bind after stop/epoch change (serverId=$serverId)")
                // /start already opened a remote session — end it so Stop does not leave orphans.
                if (serverId != null && LocalTrackingIds.isUploadable(serverId)) {
                    rememberPendingStop(serverId)
                    val stopRes = runCatching { repo.notifyStop(serverId) }
                        .getOrElse { Result.failure(it) }
                    stopRes
                        .onSuccess {
                            prefs.edit { remove(KEY_PENDING_STOP_ID) }
                        }
                        .onFailure {
                            Log.e(TAG, "Failed to stop discarded server session — queued pending stop", it)
                        }
                }
                return
            }
            val boundId = serverId!!
            sessionIdLock.withLock {
                runCatching { queueRepo.rewriteTrackingId(localId, boundId) }
                    .onFailure { Log.e(TAG, "Failed to rewrite tracking ids", it) }
                trackingId = boundId
                prefs.edit { putString(KEY_TRACKING_ID, boundId) }
            }
            SampleUploadScheduler.enqueue(this)
            Log.i(TAG, "Session bound local=$localId → server=$boundId")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to bind server session", e)
        } finally {
            isStartingSession.set(false)
        }
    }

    /** Existing session only — GPS path must never mint a new id after Stop. */
    private fun currentSessionIdOrNull(): String? {
        val existing = trackingId ?: prefs.getString(KEY_TRACKING_ID, null)
        if (existing != null) {
            trackingId = existing
        }
        return existing
    }

    /** Create-or-return local session id. Call only from [startTracking]. */
    private fun ensureLocalSessionId(): String {
        currentSessionIdOrNull()?.let { return it }
        val local = LocalTrackingIds.wrapLocal(UUID.randomUUID().toString())
        trackingId = local
        prefs.edit { putString(KEY_TRACKING_ID, local) }
        Log.d(TAG, "Created local session id=$local")
        return local
    }

    @RequiresPermission(allOf = [Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION])
    private fun startTracking() {
        if (currentState == TrackingState.TRACKING) {
            Log.d(TAG, "Already tracking, ignoring start request.")
            return
        }
        cancelPendingShutdown()
        // New collection generation so work from a prior trip cannot resume.
        val epoch = collectionEpoch.incrementAndGet()
        currentState = TrackingState.TRACKING
        tripStartedAtMs = System.currentTimeMillis()
        liveTrip.reset(tripStartedAtMs)
        speedZeroSinceMs = null
        spikeFilter.reset()
        Log.d(TAG, "Starting tracking... epoch=$epoch")

        // IMPORTANT: When started via startForegroundService(), we must call startForeground
        // within a few seconds or the system will throw ForegroundServiceDidNotStartInTimeException.
        startForeground(NOTIF_ID, buildNotification(getString(R.string.notif_starting), TrackingState.TRACKING))

        if (!PermissionsChecker.hasLocationPermission(this)) {
            postAlertNotification(getString(R.string.notif_permission))
            shutdownService()
            return
        }

        cancelAlertNotification()

        updateNotification(getString(R.string.notif_starting_tracking), TrackingState.TRACKING)

        acquireSampleClockWakeLock()

        // Register acceleration sensor. TYPE_LINEAR_ACCELERATION is gravity-compensated
        // but still in device axes, so TYPE_ROTATION_VECTOR comes along to rotate it into
        // the world frame and to expose the phone's tilt for the handling check.
        synchronized(motionLock) {
            motionWindow.reset()
            rotationMatrix = null
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }

        // Always have a session id (local until /start succeeds). Only Start may create it.
        val isNewTrip = currentSessionIdOrNull() == null
        ensureLocalSessionId()
        Log.d(TAG, "Tracking ID: $trackingId")

        // Fault codes once per trip, at its start only: a sticky restart resuming the
        // same session id is not a new trip. The OBD loop does the (slow) read.
        tripFaultCodeToken = if (isNewTrip) ObdBleManager.requestTripStartFaultCodes() else null

        serviceScope.launch(Dispatchers.IO) {
            tryBindServerSession(epochAtStart = epoch)
        }

        // GPS updates only refresh the cached fix; the sample clock does the recording.
        gpsLocator.start { loc -> cacheLocation(loc) }

        startSampleClock(epoch)
    }

    /**
     * Caches the latest fix and feeds GPS speed to the OBD spike filter.
     *
     * The location provider no longer drives sampling: a missing, late or inaccurate
     * fix cannot stop engine telemetry from being recorded, it only means the next
     * sample goes out without coordinates.
     */
    private fun cacheLocation(loc: Location) {
        if (currentState != TrackingState.TRACKING) return
        lastLocation = loc
        if (loc.hasSpeed()) {
            ObdBleManager.noteGpsSpeed(loc.speed.toDouble() * 3.6)
        }
    }

    /**
     * Fixed 1 Hz sample clock, independent of GPS and of the OBD poll rate.
     *
     * Wall time is deliberately not used for pacing: the deadline advances on
     * [SystemClock.elapsedRealtime] so a clock correction cannot stall or burst the
     * loop, and a deadline already in the past is reset rather than caught up on.
     */
    private fun startSampleClock(epochAtStart: Long) {
        sampleClockJob?.cancel()
        sampleClockJob = serviceScope.launch(Dispatchers.IO) {
            var nextAtMs = SystemClock.elapsedRealtime()
            while (isActive) {
                nextAtMs += SAMPLE_INTERVAL_MS
                val sleepMs = nextAtMs - SystemClock.elapsedRealtime()
                if (sleepMs > 0L) {
                    delay(sleepMs)
                } else {
                    // Fell behind (doze, long IO). Resync instead of firing a burst.
                    nextAtMs = SystemClock.elapsedRealtime()
                }
                if (!TrackingCollectionGate.shouldCollect(
                        epochAtStart = epochAtStart,
                        currentEpoch = collectionEpoch.get(),
                        isTracking = currentState == TrackingState.TRACKING,
                        sessionId = currentSessionIdOrNull(),
                    )
                ) {
                    return@launch
                }
                runCatching { recordSampleTick(epochAtStart) }
                    .onFailure { Log.e(TAG, "Sample tick failed", it) }
            }
        }
    }

    private fun stopSampleClock() {
        sampleClockJob?.cancel()
        sampleClockJob = null
    }

    /**
     * Records one sample: the engine snapshot always, coordinates only when the car's
     * position is actually known.
     */
    private suspend fun recordSampleTick(epochAtStart: Long) {
        val sessionId = currentSessionIdOrNull()
        if (!TrackingCollectionGate.shouldCollect(
                epochAtStart = epochAtStart,
                currentEpoch = collectionEpoch.get(),
                isTracking = currentState == TrackingState.TRACKING,
                sessionId = sessionId,
            )
        ) {
            return
        }
        val id = sessionId!!

        // Keep trying to bind server session in background (never mint a new local id here).
        // Launched, not awaited: /start is a network call and the 1 Hz clock must not wait on it.
        if (!LocalTrackingIds.isUploadable(id)) {
            serviceScope.launch(Dispatchers.IO) { tryBindServerSession(epochAtStart = epochAtStart) }
        }

        // Stop may have landed during bind attempt.
        if (!TrackingCollectionGate.shouldCollect(
                epochAtStart = epochAtStart,
                currentEpoch = collectionEpoch.get(),
                isTracking = currentState == TrackingState.TRACKING,
                sessionId = currentSessionIdOrNull(),
            )
        ) {
            return
        }

        val nowMs = System.currentTimeMillis()
        val motion = synchronized(motionLock) { motionWindow.drain() }
        val accMag = motion?.peakMps2 ?: 0.0

        val fix = lastLocation
        val fixUsable = GpsFixFreshness.isUsable(
            fixAgeMs = fix?.let {
                (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000L
            },
            accuracyMeters = fix?.takeIf { it.hasAccuracy() }?.accuracy?.toDouble(),
            maxAccuracyMeters = maxAccurancyMetters,
        )
        // A fix too old or too coarse must not feed the spike filter either.
        val gpsSpeedMps = fix?.takeIf { fixUsable && it.hasSpeed() }?.speed?.toDouble()

        // Snapshot latest OBD metrics (updated independently at max BLE rate).
        val pidValues = ObdBleManager.pidValues.value
        val cleaned = spikeFilter.accept(
            speedKph = pidValues["0d"],
            rpm = pidValues["0c"],
            nowMs = nowMs,
            gpsSpeedKph = gpsSpeedMps?.times(3.6),
        )
        speedZeroSinceMs = GpsRecordingGate.nextZeroSinceMs(
            previousZeroSinceMs = speedZeroSinceMs,
            lastValidObdSpeedKph = cleaned.speedKph,
            nowMs = nowMs,
        )

        when (SampleRecordingGate.decide(
            ecuConnected = ObdBleManager.ecuConnected.value,
            vehicleOn = ObdBleManager.vehicleOn.value,
        )) {
            SampleTickDecision.PAUSED_OBD_DISCONNECTED -> {
                updateLiveTrackingNotification(getString(R.string.notif_paused_obd), epochAtStart)
                return
            }
            SampleTickDecision.PAUSED_VEHICLE_OFF -> {
                updateLiveTrackingNotification(getString(R.string.notif_paused_off), epochAtStart)
                return
            }
            SampleTickDecision.RECORD -> Unit
        }

        val position = resolveSamplePosition(
            fix = fix,
            fixUsable = fixUsable,
            obdSpeedKph = cleaned.speedKph,
            gpsSpeedMps = gpsSpeedMps,
            nowMs = nowMs,
        )
        if (position != null) {
            GpsDataSource.updateLocation(
                LocationData(
                    latitude = position.latitude,
                    longitude = position.longitude,
                    accuracy = position.accuracy,
                )
            )
        }

        // Final gate before enqueue — covers Stop during filtering above.
        val enqueueId = currentSessionIdOrNull()
        if (!TrackingCollectionGate.shouldCollect(
                epochAtStart = epochAtStart,
                currentEpoch = collectionEpoch.get(),
                isTracking = currentState == TrackingState.TRACKING,
                sessionId = enqueueId,
            )
        ) {
            return
        }

        // Only the first sample after the trip-start read carries its result.
        val faultCodes = tripFaultCodeToken?.let { token ->
            ObdBleManager.takeTripStartFaultCodes(token)?.also { tripFaultCodeToken = null }
        }

        liveTrip.tick(
            nowMs = nowMs,
            speedKmh = cleaned.speedKph,
            fuelLph = CockpitPresenter.effectiveFuelLph(
                FuelClass.fromName(appSettings.fuelClass),
                cleaned.rpm,
                pidValues["ff125a"],
            ),
            packKw = pidValues[HvBatteryReading.KEY_PACK_KW],
        )

        val sample = Sample(
            trackingId = enqueueId!!,
            recordedAt = nowMs,
            lat = position?.latitude,
            lon = position?.longitude,
            acc = position?.accuracy,

            vehicleEngineRpm = cleaned.rpm,
            vehicleSpeedKph = cleaned.speedKph,
            fuelConsumptionRate = pidValues["ff125a"],
            engineLoadPct = pidValues["04"],
            absoluteEngineLoadPct = pidValues["43"],
            shortTermFuelTrimPct = pidValues["06"],
            longTermFuelTrimPct = pidValues["07"],
            fuelLevelPct = FuelLevelReading.fromPidValues(pidValues),

            acceleratorPedalPct = pidValues["49"],
            ambientAirTempC = pidValues["46"],

            odometerValueKm = OdometerReading.fromPidValues(pidValues),
            engineCoolantTempC = pidValues["05"],
            manifoldAbsolutePressureKpa = pidValues["0b"],
            controlModuleVoltage = pidValues["42"],
            engineOnTime = pidValues["1f"],
            // Prefer estimated when peak-air idle MAF was replaced (or no PID 0x10).
            massAirFlow = pidValues[ObdBleManager.ESTIMATED_MAF_KEY]
                ?: pidValues["10"],
            lambdaCmd = pidValues["44"],
            atmosphericPressure = pidValues["33"],
            intakeAirTemperature = pidValues["0f"],
            // Pack remaining life (PID 0x5B). PID 0x9A is not a percentage and is
            // no longer used here; it supplies battery_power_kw below instead.
            batterySocPct = pidValues["5b"],
            batteryPowerKw = pidValues[HvBatteryReading.KEY_PACK_KW],
            // Same PID 0x9A decode the dashboard's HV line shows.
            hvBatteryVoltageV = pidValues[HvBatteryReading.KEY_PACK_VOLT],
            hvBatteryCurrentA = pidValues[HvBatteryReading.KEY_PACK_AMP],
            // PID 0x31 (km since codes cleared), polled for the VW odometer delta.
            distanceSinceDtcClearKm = pidValues["31"],

            accelPeakMps2 = motion?.peakMps2,
            accelRmsMps2 = motion?.rmsMps2,
            deviceTiltDeltaDeg = motion?.tiltDeltaDeg,

            dtcCodes = faultCodes?.stored,
            pendingDtcCodes = faultCodes?.pending,
        )
        // Local enqueue only — never block collection on network.
        val toEnqueue = SampleFieldFilter.apply(sample, appSettings.sampleUploadFieldFlags())
        sessionIdLock.withLock {
            // Same trip bound to a server id since enqueueId was read: queue under that id.
            val target = currentSessionIdOrNull()
                ?.takeIf { epochAtStart == collectionEpoch.get() } ?: enqueueId
            val row = if (target == enqueueId) toEnqueue else toEnqueue.copy(trackingId = target)
            runCatching { queueRepo.enqueue(target, row) }
                .onFailure { Log.e(TAG, "Failed to enqueue sample", it) }
        }

        val speedText = cleaned.speedKph?.let { "${"%1$.0f".format(it)} km/h" } ?: "?"
        updateLiveTrackingNotification(
            buildString {
                append(getString(R.string.notif_running)).append(" v=").append(speedText)
                append(" a=").append("%1$.2f".format(accMag)).append(" m/s²")
                if (position == null) append(" · ").append(getString(R.string.notif_no_gps))
            },
            epochAtStart,
        )
    }

    /**
     * Coordinates for this sample, or `null` when the car's position is unknown.
     *
     * Never guesses: a stale fix is dropped rather than pinning the car to somewhere
     * it has already left. The one exception is a car OBD reports as parked past the
     * [GpsRecordingGate] hold, where the frozen anchor is the truth and an incoming
     * fix would only be drift.
     */
    private fun resolveSamplePosition(
        fix: Location?,
        fixUsable: Boolean,
        obdSpeedKph: Double?,
        gpsSpeedMps: Double?,
        nowMs: Long,
    ): FilteredPosition? {
        val attachFresh = GpsRecordingGate.shouldAttachFreshFix(
            lastValidObdSpeedKph = obdSpeedKph,
            speedZeroSinceMs = speedZeroSinceMs,
            nowMs = nowMs,
        )
        if (!attachFresh) return stationaryFilter.anchorOrNull()
        if (!fixUsable || fix == null) return null
        return stationaryFilter.accept(
            latitude = fix.latitude,
            longitude = fix.longitude,
            accuracy = fix.accuracy.toDouble(),
            obdSpeedKph = obdSpeedKph,
            gpsSpeedMps = gpsSpeedMps,
        )
    }

    /**
     * @return server tracking id to notify on stop, if the session was bound.
     */
    private fun stopTrackingInternal(updateWaitingNotification: Boolean): String? {
        // Invalidate in-flight GPS/bind work before clearing session so they cannot recreate it.
        collectionEpoch.incrementAndGet()

        if (currentState == TrackingState.WAITING) {
            Log.d(TAG, "Already in waiting state.")
            val lingeringId = prefs.getString(KEY_TRACKING_ID, null)
            if (lingeringId != null) {
                Log.w(TAG, "Found lingering tracking ID $lingeringId in prefs. Cleaning up.")
                prefs.edit { remove(KEY_TRACKING_ID) }
                trackingId = null
                return lingeringId.takeIf { LocalTrackingIds.isUploadable(it) }
            }
            return null
        }
        Log.d(TAG, "Stopping tracking resources.")
        currentState = TrackingState.WAITING

        stopSampleClock()
        if (::gpsLocator.isInitialized) {
            gpsLocator.stop()
        }
        sensorManager.unregisterListener(this)
        releaseSampleClockWakeLock()
        // A new trip must not inherit the previous trip's fix or parked timer.
        lastLocation = null
        speedZeroSinceMs = null
        if (tripFaultCodeToken != null) {
            tripFaultCodeToken = null
            ObdBleManager.cancelTripStartFaultCodes()
        }

        val idToStop = trackingId?.takeIf { LocalTrackingIds.isUploadable(it) }
        prefs.edit { remove(KEY_TRACKING_ID) }
        trackingId = null

        if (updateWaitingNotification) {
            updateNotification(getString(R.string.notif_paused), TrackingState.WAITING)
        }
        return idToStop
    }

    private fun stopTracking() {
        val logSnapshot = ObdDebugLog.entries.value
        val tripStart = tripStartedAtMs
        val idToStop = stopTrackingInternal(updateWaitingNotification = true)
        if (idToStop != null) {
            rememberPendingStop(idToStop)
        }
        saveTripLog(idToStop, tripStart, logSnapshot)
        serviceScope.launch(Dispatchers.IO) {
            runCatching { uploader.flushUntilEmpty() }
            flushPendingStop()
            SampleUploadScheduler.enqueue(this@ForegroundTrackingService)
        }
    }

    private fun saveTripLog(trackingId: String?, tripStart: Long, entries: List<com.domivega.gps_car.obd.ObdLogEntry>) {
        if (tripStart <= 0L) return
        TripLogStore.save(
            context = this,
            scope = serviceScope,
            trackingId = trackingId ?: "local",
            startedAtMs = tripStart,
            endedAtMs = System.currentTimeMillis(),
            entries = entries,
        )
        tripStartedAtMs = 0L
    }

    private fun shutdownService() {
        Log.d(TAG, "Shutting down service.")
        ObdBleManager.clearSawPositiveRpm()
        val myShutdown = shutdownEpoch.incrementAndGet()
        shuttingDown.set(true)
        val logSnapshot = ObdDebugLog.entries.value
        val tripStart = tripStartedAtMs
        val idToStop = stopTrackingInternal(updateWaitingNotification = false)
        if (idToStop != null) {
            rememberPendingStop(idToStop)
        }
        saveTripLog(idToStop, tripStart, logSnapshot)
        // Drop the "Running v=…" banner immediately — do not wait for leftover flush.
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Keep service alive until bounded flush completes, then stopSelf.
        serviceScope.launch(Dispatchers.IO) {
            try {
                runCatching { uploader.flushUntilEmpty() }
                flushPendingStop()
            } finally {
                SampleUploadScheduler.enqueue(this@ForegroundTrackingService)
                withContext(Dispatchers.Main) {
                    if (shutdownEpoch.get() == myShutdown && shuttingDown.get()) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun cancelPendingShutdown() {
        shuttingDown.set(false)
        shutdownEpoch.incrementAndGet()
    }

    private fun rememberPendingStop(trackingId: String) {
        if (!LocalTrackingIds.isUploadable(trackingId)) return
        prefs.edit { putString(KEY_PENDING_STOP_ID, trackingId) }
        Log.i(TAG, "Queued pending stop for trackingId=$trackingId")
    }

    /**
     * Best-effort durable `/stop`. Clears [KEY_PENDING_STOP_ID] only on success
     * so offline stops retry on next service start / flush cycle.
     */
    private suspend fun flushPendingStop() {
        val pending = prefs.getString(KEY_PENDING_STOP_ID, null)
            ?: return
        if (!LocalTrackingIds.isUploadable(pending)) {
            prefs.edit { remove(KEY_PENDING_STOP_ID) }
            return
        }
        // Revoked token: keep the durable stop for after a new token is saved.
        if (UploadPauseStore.get(this) == UploadPauseReason.DeviceUnauthorized) return
        val stopToken = appSettings.apiToken
        val result = runCatching { repo.notifyStop(pending) }.getOrElse { Result.failure(it) }
        result
            .onSuccess {
                prefs.edit { remove(KEY_PENDING_STOP_ID) }
                Log.i(TAG, "Pending stop delivered for trackingId=$pending")
            }
            .onFailure {
                Log.w(TAG, "Pending stop failed for trackingId=$pending — will retry", it)
                pauseIfDeviceUnauthorized(it, stopToken)
            }
    }

    /** 401/403 on /stop means the token was revoked: pause instead of retrying blindly. */
    private fun pauseIfDeviceUnauthorized(error: Throwable, tokenUsed: String) {
        val kind = UploadFailureClassifier.classify(error.message ?: error.toString())
        if (kind == UploadFailureKind.DeviceUnauthorized) {
            UploadPauseStore.pause(this, UploadPauseReason.DeviceUnauthorized, tokenUsed)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopSampleClock()
        releaseSampleClockWakeLock()
        if (::gpsLocator.isInitialized) {
            gpsLocator.stop()
        }
        sensorManager.unregisterListener(this)
        if (::uploader.isInitialized) {
            uploader.stop()
        }
        serviceScope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onSensorChanged(event: SensorEvent?) {
        val values = event?.values ?: return
        when (event.sensor?.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                val m = FloatArray(9)
                SensorManager.getRotationMatrixFromVector(m, values)
                synchronized(motionLock) { rotationMatrix = m }
            }

            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (values.size < 3) return
                val x = values[0].toDouble()
                val y = values[1].toDouble()
                val z = values[2].toDouble()
                synchronized(motionLock) {
                    val horizontal = MotionMath.horizontalMagnitude(rotationMatrix, x, y, z)
                    // No orientation yet means no comparable number; skip the reading
                    // rather than record a device-frame value that means nothing.
                    if (horizontal != null) {
                        motionWindow.add(horizontal, MotionMath.tiltVector(rotationMatrix))
                    }
                }
            }
        }
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // Notification helpers
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Using IMPORTANCE_DEFAULT ensures the notification is not hidden by the system (e.g. collapsed).
            // We use setOnlyAlertOnce(true) in the builder to prevent constant noise on updates.
            val channel = NotificationChannel(CHANNEL_ID, getString(R.string.channel_tracking), NotificationManager.IMPORTANCE_DEFAULT)
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun createAlertNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(ALERTS_CHANNEL_ID, getString(R.string.channel_alerts), NotificationManager.IMPORTANCE_HIGH).apply {
                description = getString(R.string.channel_alerts_desc)
            }
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String, state: TrackingState): Notification {
        val actionIntent: Intent
        val actionTitle: String
        val actionIcon: Int

        when (state) {
            TrackingState.TRACKING -> {
                actionIntent = Intent(this, ServiceControlReceiver::class.java).apply { action = ACTION_STOP }
                actionTitle = getString(R.string.notif_action_stop)
                actionIcon = android.R.drawable.ic_media_pause
            }
            TrackingState.WAITING -> {
                actionIntent = Intent(this, ServiceControlReceiver::class.java).apply { action = ACTION_SHUTDOWN }
                actionTitle = getString(R.string.notif_action_shutdown)
                actionIcon = android.R.drawable.ic_lock_power_off
            }
        }

        val pAction = PendingIntent.getBroadcast(
            this, 0, actionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (PendingIntent.FLAG_IMMUTABLE)
        )

        val openAppIntent = Intent(this, MainActivity::class.java)
        val pOpen = PendingIntent.getActivity(
            this, 1, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (PendingIntent.FLAG_IMMUTABLE)
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("GPSCarTracking")
            .setContentText(text)
            .setContentIntent(pOpen)
            .setOngoing(true) // Always ongoing
            .setOnlyAlertOnce(true) // Prevent noise on updates
            .addAction(actionIcon, actionTitle, pAction)

        // Android 12+: Ensure notification shows immediately and is persistent
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        return builder.build()
    }

    private fun postAlertNotification(text: String) {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val pOpen = PendingIntent.getActivity(
            this, 1001, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (PendingIntent.FLAG_IMMUTABLE)
        )

        val notification = NotificationCompat.Builder(this, ALERTS_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("GPSCarTracking")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pOpen)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(ALERT_NOTIF_ID, notification)
    }

    private fun cancelAlertNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.cancel(ALERT_NOTIF_ID) }
    }

    private fun updateLiveTrackingNotification(text: String, epochAtStart: Long) {
        if (!TrackingNotificationGate.shouldPublishLiveTrackingStatus(
                isTracking = currentState == TrackingState.TRACKING,
                shuttingDown = shuttingDown.get(),
                epochAtStart = epochAtStart,
                currentEpoch = collectionEpoch.get(),
            )
        ) {
            return
        }
        updateNotification(text, TrackingState.TRACKING)
    }

    private fun updateNotification(text: String, state: TrackingState) {
        if (shuttingDown.get() && state == TrackingState.TRACKING) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text, state))
    }

    /**
     * A foreground service keeps the process alive but does not keep the CPU awake.
     * With GPS callbacks no longer driving collection, the sample clock needs its own
     * hold, or the 1 Hz cadence would silently depend on OBD Bluetooth traffic
     * happening to wake the device.
     */
    private fun acquireSampleClockWakeLock() {
        if (sampleClockWakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        sampleClockWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            .apply {
                setReferenceCounted(false)
                runCatching { acquire() }
                    .onFailure { Log.e(TAG, "Failed to acquire sample clock wake lock", it) }
            }
    }

    private fun releaseSampleClockWakeLock() {
        val lock = sampleClockWakeLock ?: return
        sampleClockWakeLock = null
        if (lock.isHeld) {
            runCatching { lock.release() }
                .onFailure { Log.e(TAG, "Failed to release sample clock wake lock", it) }
        }
    }

    private fun maybeSuggestDisableBatteryOptimization() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val pkg = packageName
        val ignoring = pm.isIgnoringBatteryOptimizations(pkg)

        if (!ignoring) {
            val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData("package:$pkg".toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { startActivity(intent) }
        }
    }

    companion object {
        const val TAG = "TrackingService"

        /** Sample cadence. Engine telemetry is recorded at this rate with or without GPS. */
        const val SAMPLE_INTERVAL_MS = 1_000L
        private const val WAKE_LOCK_TAG = "gps_car:sample_clock"
        const val CHANNEL_ID = "gps_tracking_channel"
        const val ALERTS_CHANNEL_ID = "gps_alerts_channel"
        const val NOTIF_ID = 42
        const val ALERT_NOTIF_ID = 43

        const val ACTION_START_WAITING = "com.domivega.gps_car.action.START_WAITING"
        const val ACTION_START = "com.domivega.gps_car.action.START_TRACKING"
        const val KEY_PENDING_STOP_ID = "pending_stop_tracking_id"
        const val ACTION_STOP = "com.domivega.gps_car.action.STOP_TRACKING"
        const val ACTION_SHUTDOWN = "com.domivega.gps_car.action.SHUTDOWN"

        // Keys are public so other components can read current running state safely
        const val KEY_TRACKING_ID = "tracking_id"
    }
}

object PermissionsChecker {
    fun hasLocationPermission(ctx: Context): Boolean {
        val fine = androidx.core.content.ContextCompat.checkSelfPermission(
            ctx, Manifest.permission.ACCESS_FINE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val coarse = androidx.core.content.ContextCompat.checkSelfPermission(
            ctx, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }
}
