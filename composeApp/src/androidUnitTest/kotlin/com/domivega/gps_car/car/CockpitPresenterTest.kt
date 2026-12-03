package com.domivega.gps_car.car

import com.domivega.gps_car.fuel.FuelClass
import com.domivega.gps_car.fuel.FuelTypePreset
import com.domivega.gps_car.ui.state.DashboardState
import com.domivega.gps_car.ui.state.Reading
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CockpitPresenterTest {
    private fun present(state: DashboardState, fuel: FuelClass, trip: TripAccumulator = TripAccumulator()) =
        CockpitPresenter.present(state, fuel, FuelTypePreset.defaultGrade(fuel), trip)

    @Test
    fun hybridAtRpmZeroIsOnAndBurnsNoFuel() {
        val state = DashboardState(
            rpm = Reading(0.0), speed = Reading(30.0), hvPackKw = 12.0,
            fuelRateLph = 0.8, ecuConnected = true,
        )
        assertNull(CockpitPresenter.effectiveFuelLph(state, FuelClass.HYBRID))
        val m = present(state, FuelClass.HYBRID)
        assertEquals(FlowMode.EV, m.mode)
        assertEquals("Engine stopped · car on", m.gaugeNote)
        assertEquals(Metric("Fuel flow", "—", "engine off"), m.metrics[0])
    }

    @Test
    fun hybridWithEngineRunningShowsLitres() {
        val m = present(DashboardState(rpm = Reading(1800.0), fuelRateLph = 2.9), FuelClass.HYBRID)
        assertEquals(FlowMode.ENGINE, m.mode)
        assertEquals("Engine → wheels · 2.9 L/h", m.flowCaption)
    }

    @Test
    fun electricNeverUsesLitresOrRpm() {
        val state = DashboardState(
            rpm = Reading(0.0), speed = Reading(60.0), hvPackKw = 9.0,
            hvSocPct = 71.0, fuelRateLph = 3.0, fuelLevel = Reading(40.0),
        )
        val m = present(state, FuelClass.FULL_ELECTRIC)
        assertNull(CockpitPresenter.effectiveFuelLph(state, FuelClass.FULL_ELECTRIC))
        assertEquals("kW", m.gaugeUnit)
        assertEquals(Metric("Now", "15.0", "kWh/100"), m.metrics[0])
        assertTrue(m.metrics.none { it.unit.startsWith("L") })
        assertEquals("State of charge", m.levelLabel)
        assertEquals("71 %", m.levelText)
    }

    @Test
    fun electricNegativePowerIsRegen() {
        val m = present(DashboardState(hvPackKw = -8.2), FuelClass.FULL_ELECTRIC)
        assertEquals(FlowMode.REGEN, m.mode)
        assertEquals("Wheels → battery · 8.2 kW recovered", m.flowCaption)
        assertTrue(m.gaugeFraction < m.gaugeZeroAt)
    }

    @Test
    fun dieselShowsGradeAndEarlierRedZone() {
        val m = present(DashboardState(rpm = Reading(2000.0)), FuelClass.DIESEL)
        assertEquals("Diesel · B7", m.fuelChip)
        assertTrue(m.gaugeRedFrom!! < present(DashboardState(), FuelClass.GASOLINE).gaugeRedFrom!!)
    }

    @Test
    fun instantConsumptionHiddenWhenAlmostStopped() {
        val m = present(DashboardState(rpm = Reading(800.0), speed = Reading(1.0), fuelRateLph = 0.7), FuelClass.GASOLINE)
        assertEquals("—", m.metrics[0].value)
    }

    @Test
    fun tripAccumulatorIntegratesAndCapsGaps() {
        val trip = TripAccumulator()
        trip.reset(0)
        for (s in 0..60) trip.tick(s * 1_000L, 60.0, 6.0, null) // one minute at 1 Hz
        assertEquals(1.0, trip.distanceKm, 1e-9)
        assertEquals(0.1, trip.fuelLiters, 1e-9)
        trip.tick(3_600_000, 60.0, 6.0, null) // 59 min gap: integration capped to 5 s...
        assertEquals(1.0 + 60.0 * 5 / 3600, trip.distanceKm, 1e-9)
        assertEquals(3_600_000L, trip.elapsedMs) // ...but trip time is wall time since start
        val m = present(DashboardState(), FuelClass.GASOLINE, trip)
        assertEquals("Trip avg", m.metrics[1].label)
        assertEquals("10.0", m.metrics[1].value)
        assertEquals("1:00", m.metrics[3].value)
    }

    @Test
    fun tripResetStartsANewTrip() {
        val trip = TripAccumulator()
        trip.reset(0)
        trip.tick(0, 50.0, 5.0, 10.0)
        trip.tick(1_000, 50.0, 5.0, 10.0)
        trip.reset(10_000)
        assertEquals(0.0, trip.distanceKm)
        assertEquals(0.0, trip.energyKwh)
        assertEquals(0L, trip.elapsedMs)
    }
}
