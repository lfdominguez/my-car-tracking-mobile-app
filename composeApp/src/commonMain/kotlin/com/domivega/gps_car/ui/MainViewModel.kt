package com.domivega.gps_car.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.domivega.gps_car.data.CarMetricSource
import com.domivega.gps_car.data.queue.QueueHealthMessages
import com.domivega.gps_car.data.queue.UploadStatusDataSource
import com.domivega.gps_car.objects.GpsDataSource
import com.domivega.gps_car.obd.FuelLevelReading
import com.domivega.gps_car.obd.HvBatteryReading
import com.domivega.gps_car.obd.OdometerReading
import com.domivega.gps_car.ui.state.DashboardState
import com.domivega.gps_car.ui.state.Reading
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

class MainViewModel(
    private val carMetricSource: CarMetricSource,
    private val gpsDataSource: GpsDataSource = GpsDataSource,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DashboardState())
    val uiState: StateFlow<DashboardState> = _uiState.asStateFlow()

    init {
        dashboardStates(carMetricSource, gpsDataSource)
            .onEach { newState ->
                _uiState.value = newState.copy(isTracking = _uiState.value.isTracking)
            }.launchIn(viewModelScope)
    }

    fun updateTrackingState(isTracking: Boolean) {
        _uiState.value = _uiState.value.copy(isTracking = isTracking)
    }
}

/**
 * Readings plus their freshness, collapsed so [combine] stays within 5 sources.
 *
 * [values] is the staleness-swept map — the same one telemetry uploads — so a
 * gauge can never outlive its PID's expiry budget. [lastGood] keeps the unswept
 * map for the Debug Console's raw PID list, where "last seen" is the point.
 */
private data class ObdSnapshot(
    val values: Map<String, Double>,
    val lastGood: Map<String, Double>,
    val staleKeys: Set<String>,
    val ecuConnected: Boolean,
)

private fun ObdSnapshot.reading(pidKey: String?, value: Double?): Reading? {
    if (value == null) return null
    val stale = pidKey != null && staleKeys.any { it.equals(pidKey, ignoreCase = true) }
    return Reading(value = value, isStale = stale)
}

/**
 * Live dashboard state built only from process-wide sources, so both the phone UI
 * and the Android Auto screen can collect it without an Activity. [DashboardState.isTracking]
 * and [DashboardState.obdEnabled] are left at defaults for the caller to supply.
 */
fun dashboardStates(
    carMetricSource: CarMetricSource,
    gpsDataSource: GpsDataSource = GpsDataSource,
): Flow<DashboardState> {
    val obd = combine(
        carMetricSource.pidValues,
        carMetricSource.pidLastGood,
        carMetricSource.pidStale,
        carMetricSource.ecuConnected,
        ::ObdSnapshot,
    )

    return combine(
        obd,
        carMetricSource.obdConnectionStatus,
        gpsDataSource.locationFlow,
        UploadStatusDataSource.status,
        UploadStatusDataSource.pauseReason,
    ) { snapshot, obdConnectionStatus, location, uploadStatus, pauseReason ->
        val pidValues = snapshot.values

        // A missing PID stays null. Coalescing to 0.0 is what made the RPM and
        // engine-load gauges slam to zero every time a reading expired.
        val speed = snapshot.reading("0d", pidValues["0d"])
        val rpm = snapshot.reading("0c", pidValues["0c"])
        val engineLoad = snapshot.reading("04", pidValues["04"])
        val fuelLevel = snapshot.reading(
            FuelLevelReading.sourceKey(pidValues),
            FuelLevelReading.fromPidValues(pidValues),
        )
        val odometerKm = OdometerReading.fromPidValues(pidValues)

        val isGpsLocked = location.accuracy != -1.0 && location.accuracy < 50.0

        val uploadWarning = QueueHealthMessages.warning(
            failedCount = uploadStatus.failedCount,
            deadCount = uploadStatus.deadCount,
            lastFlushOk = uploadStatus.lastFlushOk,
            lastError = uploadStatus.lastError,
        )

        DashboardState(
            rpm = rpm,
            speed = speed,
            engineLoad = engineLoad,
            fuelLevel = fuelLevel,
            odometerKm = odometerKm,
            hvPackKw = pidValues[HvBatteryReading.KEY_PACK_KW],
            hvPackVolts = pidValues[HvBatteryReading.KEY_PACK_VOLT],
            hvPackAmps = pidValues[HvBatteryReading.KEY_PACK_AMP],
            hvSocPct = pidValues["5b"],
            fuelRateLph = pidValues["ff125a"],
            isGpsLocked = isGpsLocked,
            ecuConnected = snapshot.ecuConnected,
            uploadWarning = uploadWarning,
            uploadPausedMessage = QueueHealthMessages.pauseMessage(pauseReason),
            obdConnectionStatus = obdConnectionStatus,
            pidValues = snapshot.lastGood,
            pidNames = carMetricSource.pidNames,
        )
    }
}
