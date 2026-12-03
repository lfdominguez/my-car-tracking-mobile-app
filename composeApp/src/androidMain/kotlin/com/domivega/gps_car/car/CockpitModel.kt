package com.domivega.gps_car.car

import com.domivega.gps_car.fuel.FuelClass
import com.domivega.gps_car.fuel.FuelTypePreset
import com.domivega.gps_car.ui.state.DashboardState
import java.util.Locale

/** Which energy path the flow diagram shows. */
enum class FlowMode(val badge: String) {
    ENGINE("ENGINE DRIVE"),
    EV("EV MODE"),
    REGEN("REGEN"),
    OFF("STANDBY"),
}

data class Metric(val label: String, val value: String, val unit: String)

/**
 * Everything the Android Auto cockpit draws, already formatted. Pure so the fuel-class
 * rules (hybrid RPM 0 while on, EV never in litres) are unit-tested without a Surface.
 */
data class CockpitModel(
    val fuelClass: FuelClass,
    /** Needle position on the 270° arc, 0..1. */
    val gaugeFraction: Float,
    /** Where the gauge's zero sits (0 for a tachometer, >0 for the EV power gauge). */
    val gaugeZeroAt: Float,
    /** Red-zone start as an arc fraction, or null when the gauge has none. */
    val gaugeRedFrom: Float?,
    val gaugeValue: String,
    val gaugeUnit: String,
    /** Green note under the gauge (hybrid engine stopped, EV regenerating). */
    val gaugeNote: String?,
    val barLabel: String,
    val barFraction: Float,
    val mode: FlowMode,
    val flowCaption: String,
    /** Needle on the ECO/POWER (or CHARGE/ECO/POWER) bar, 0..1. */
    val ecoNeedle: Float,
    val speed: String,
    val fuelChip: String,
    val metrics: List<Metric>,
    val levelLabel: String,
    val levelFraction: Float?,
    val levelText: String,
    val odometer: String,
    /** Status chips (label, ok) for GPS, OBD and upload. */
    val chips: List<Pair<String, Boolean>>,
)

/**
 * Process-wide totals of the active trip. [com.domivega.gps_car.ForegroundTrackingService]
 * resets it on trip start and ticks it with every 1 Hz sample, so the car screen shows the
 * whole trip no matter when Android Auto connected.
 */
val liveTrip = TripAccumulator()

/** Integrates distance, fuel and energy over wall-clock time for the current trip. */
class TripAccumulator {
    @Volatile var distanceKm = 0.0; private set
    @Volatile var fuelLiters = 0.0; private set
    @Volatile var energyKwh = 0.0; private set
    @Volatile private var startMs: Long? = null
    @Volatile private var lastMs: Long? = null

    /** Wall time since the trip started, up to the latest tick. */
    val elapsedMs: Long get() {
        val start = startMs ?: return 0L
        return ((lastMs ?: start) - start).coerceAtLeast(0L)
    }

    @Synchronized
    fun reset(nowMs: Long) {
        distanceKm = 0.0; fuelLiters = 0.0; energyKwh = 0.0; startMs = nowMs; lastMs = null
    }

    /** [fuelLph] must already be null when liquid fuel does not apply (hybrid at RPM 0). */
    @Synchronized
    fun tick(nowMs: Long, speedKmh: Double?, fuelLph: Double?, packKw: Double?) {
        if (startMs == null) startMs = nowMs
        val prev = lastMs
        lastMs = nowMs
        if (prev == null) return
        // Cap the integration step so a stalled tick does not book phantom distance.
        val dtH = (nowMs - prev).coerceIn(0L, MAX_STEP_MS) / 3_600_000.0
        speedKmh?.let { distanceKm += it * dtH }
        fuelLph?.let { fuelLiters += it * dtH }
        packKw?.let { energyKwh += it * dtH }
    }

    private companion object { const val MAX_STEP_MS = 5_000L }
}

object CockpitPresenter {
    private const val TACH_MAX_RPM = 7000.0
    private const val EV_MIN_KW = -60.0
    private const val EV_MAX_KW = 150.0
    private const val REGEN_MAX_KW = 60.0
    private const val CHARGE_ZONE = 0.22f
    /** Below this speed an instantaneous per-100-km figure is noise. */
    private const val MIN_SPEED_FOR_RATE = 3.0

    fun present(
        state: DashboardState,
        fuelClass: FuelClass,
        grade: FuelTypePreset,
        trip: TripAccumulator,
        pendingUploads: Int = 0,
    ): CockpitModel {
        val rpm = state.rpm?.value
        val speed = state.speed?.value
        val kw = state.hvPackKw
        val load = state.engineLoad?.value
        val fuelLph = effectiveFuelLph(state, fuelClass)
        val electric = fuelClass == FuelClass.FULL_ELECTRIC

        val mode = when (fuelClass) {
            FuelClass.FULL_ELECTRIC -> if ((kw ?: 0.0) < 0.0) FlowMode.REGEN else FlowMode.EV
            FuelClass.HYBRID -> when {
                (rpm ?: 0.0) > 0.0 -> FlowMode.ENGINE
                (kw ?: 0.0) < 0.0 -> FlowMode.REGEN
                else -> FlowMode.EV
            }
            else -> if ((rpm ?: 0.0) > 0.0) FlowMode.ENGINE else FlowMode.OFF
        }

        val gaugeFraction: Float
        val gaugeZero: Float
        val gaugeValue: String
        val gaugeUnit: String
        val red: Float?
        val note: String?
        if (electric) {
            gaugeZero = frac(0.0, EV_MIN_KW, EV_MAX_KW)
            gaugeFraction = kw?.let { frac(it, EV_MIN_KW, EV_MAX_KW) } ?: gaugeZero
            gaugeValue = kw?.let { fmt("%.0f", it) } ?: DASH
            gaugeUnit = "kW"
            red = null
            note = if (mode == FlowMode.REGEN) "Regenerating" else null
        } else {
            gaugeZero = 0f
            gaugeFraction = rpm?.let { frac(it, 0.0, TACH_MAX_RPM) } ?: 0f
            gaugeValue = rpm?.let { fmt("%.1f", it / 1000.0) } ?: DASH
            gaugeUnit = "×1000 rpm"
            red = if (fuelClass == FuelClass.DIESEL) 4500f / 7000f else 6000f / 7000f
            note = if (fuelClass == FuelClass.HYBRID && rpm == 0.0 && state.ecuConnected) {
                "Engine stopped · car on"
            } else {
                null
            }
        }

        val (barLabel, barFraction) = if (electric) {
            val regen = kw?.takeIf { it < 0 }?.let { frac(-it, 0.0, REGEN_MAX_KW) } ?: 0f
            val volts = state.hvPackVolts?.let { " · ${fmt("%.0f", it)} V" } ?: ""
            "Regen of max (60 kW)$volts" to regen
        } else {
            "Engine load ${load?.let { fmt("%.0f", it) + " %" } ?: DASH}" to
                (load?.let { frac(it, 0.0, 100.0) } ?: 0f)
        }

        val caption = when (mode) {
            FlowMode.ENGINE -> "Engine → wheels" + (fuelLph?.let { " · ${fmt("%.1f", it)} L/h" } ?: "")
            FlowMode.EV -> "Battery → wheels" +
                (state.hvPackVolts?.let { " · ${fmt("%.0f", it)} V" } ?: "") +
                (state.hvPackAmps?.let { " · ${fmt("%.0f", it)} A" } ?: "")
            FlowMode.REGEN -> "Wheels → battery · ${fmt("%.1f", -(kw ?: 0.0))} kW recovered"
            FlowMode.OFF -> "Engine off"
        }

        val ecoNeedle = if (fuelClass.usesBattery && kw != null) {
            if (kw < 0) CHARGE_ZONE * (1f - frac(-kw, 0.0, REGEN_MAX_KW))
            else CHARGE_ZONE + (1f - CHARGE_ZONE) * frac(kw, 0.0, EV_MAX_KW)
        } else {
            load?.let { frac(it, 0.0, 100.0) } ?: 0f
        }

        val metrics = when (fuelClass) {
            FuelClass.FULL_ELECTRIC -> listOf(
                Metric("Now", perHundred(kw, speed), "kWh/100"),
                Metric("Trip energy", fmt("%.1f", trip.energyKwh), "kWh"),
                distance(trip),
                time(trip),
            )
            FuelClass.HYBRID -> listOf(
                if (fuelLph == null && rpm == 0.0) Metric("Fuel flow", DASH, "engine off")
                else Metric("Fuel flow", fuelLph?.let { fmt("%.1f", it) } ?: DASH, "L/h"),
                Metric("HV pack", kw?.let { fmt("%.1f", it) } ?: DASH, "kW"),
                tripAvgFuel(trip),
                distance(trip),
            )
            else -> listOf(
                Metric("Now", perHundred(fuelLph, speed), "L/100"),
                tripAvgFuel(trip),
                distance(trip),
                time(trip),
            )
        }

        val levelPct = if (electric) state.hvSocPct else state.fuelLevel?.value
        return CockpitModel(
            fuelClass = fuelClass,
            gaugeFraction = gaugeFraction,
            gaugeZeroAt = gaugeZero,
            gaugeRedFrom = red,
            gaugeValue = gaugeValue,
            gaugeUnit = gaugeUnit,
            gaugeNote = note,
            barLabel = barLabel,
            barFraction = barFraction,
            mode = mode,
            flowCaption = caption,
            ecoNeedle = ecoNeedle,
            speed = speed?.let { fmt("%.0f", it) } ?: DASH,
            fuelChip = when (fuelClass) {
                FuelClass.DIESEL -> "Diesel · ${grade.name}"
                FuelClass.FULL_ELECTRIC -> "Full electric"
                else -> fuelClass.displayName
            },
            metrics = metrics,
            levelLabel = if (electric) "State of charge" else "Fuel tank",
            levelFraction = levelPct?.let { frac(it, 0.0, 100.0) },
            levelText = levelPct?.let { fmt("%.0f", it) + " %" } ?: DASH,
            odometer = state.odometerKm?.let { "ODO " + fmt("%,.0f", it) + " km" } ?: "ODO $DASH",
            chips = listOf(
                "GPS" to state.isGpsLocked,
                "OBD" to state.ecuConnected,
                when {
                    state.uploadPausedMessage != null -> "Upload paused" to false
                    state.uploadWarning != null || pendingUploads > 0 ->
                        "Upload · $pendingUploads queued" to false
                    else -> "Synced" to true
                },
            ),
        )
    }

    /** Liquid fuel flow, or null where litres do not apply (EV; hybrid with the engine stopped). */
    fun effectiveFuelLph(state: DashboardState, fuelClass: FuelClass): Double? =
        effectiveFuelLph(fuelClass, state.rpm?.value, state.fuelRateLph)

    fun effectiveFuelLph(fuelClass: FuelClass, rpm: Double?, fuelRateLph: Double?): Double? = when {
        !fuelClass.usesLiquidFuel -> null
        fuelClass.liquidFuelRequiresRpm && (rpm ?: 0.0) <= 0.0 -> null
        else -> fuelRateLph
    }

    private fun perHundred(perHour: Double?, speed: Double?): String =
        if (perHour == null || speed == null || speed < MIN_SPEED_FOR_RATE) DASH
        else fmt("%.1f", perHour / speed * 100.0)

    private fun tripAvgFuel(trip: TripAccumulator) = Metric(
        "Trip avg",
        if (trip.distanceKm < 0.1) DASH else fmt("%.1f", trip.fuelLiters / trip.distanceKm * 100.0),
        "L/100",
    )

    private fun distance(trip: TripAccumulator) = Metric("Distance", fmt("%.1f", trip.distanceKm), "km")

    private fun time(trip: TripAccumulator): Metric {
        val min = trip.elapsedMs / 60_000
        return Metric("Time", "%d:%02d".format(min / 60, min % 60), "h:min")
    }

    private fun frac(v: Double, min: Double, max: Double): Float =
        ((v - min) / (max - min)).coerceIn(0.0, 1.0).toFloat()

    private fun fmt(pattern: String, v: Double) = String.format(Locale.US, pattern, v)

    const val DASH = "—"
}
