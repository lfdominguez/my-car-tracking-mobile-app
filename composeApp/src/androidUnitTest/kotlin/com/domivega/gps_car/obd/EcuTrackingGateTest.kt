package com.domivega.gps_car.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EcuTrackingGateTest {

    @Test
    fun `connected state never stops tracking`() {
        assertFalse(
            EcuTrackingGate.shouldStopForDisconnect(
                disconnectStartedAtMs = null,
                nowMs = 100_000L,
            ),
        )
    }

    @Test
    fun `dropout while moving gets the long grace`() {
        assertEquals(EcuTrackingGate.DEFAULT_STOP_GRACE_MS, EcuTrackingGate.graceFor(false))
        assertEquals(EcuTrackingGate.MOVING_DROPOUT_GRACE_MS, EcuTrackingGate.graceFor(true))
        // 16:20:33 mute → 16:22:08 trip end in the log; the moving grace keeps it alive.
        val decision = EcuTrackingGate.evaluate(
            vehicleOn = false,
            isTracking = true,
            disconnectStartedAtMs = 0L,
            nowMs = 95_000L,
            graceMs = EcuTrackingGate.graceFor(true),
        )
        assertEquals(EcuTrackingAction.None, decision.action)
        // ...but the trip still ends once the moving grace runs out.
        val end = EcuTrackingGate.evaluate(
            vehicleOn = false,
            isTracking = true,
            disconnectStartedAtMs = 0L,
            nowMs = EcuTrackingGate.MOVING_DROPOUT_GRACE_MS,
            graceMs = EcuTrackingGate.graceFor(true),
        )
        assertEquals(EcuTrackingAction.EndTrip, end.action)
    }

    @Test
    fun `brief disconnect within grace keeps trip alive`() {
        val start = 1_000L
        assertFalse(
            EcuTrackingGate.shouldStopForDisconnect(
                disconnectStartedAtMs = start,
                nowMs = start + 30_000L,
                graceMs = 90_000L,
            ),
        )
        assertFalse(
            EcuTrackingGate.shouldStopForDisconnect(
                disconnectStartedAtMs = start,
                nowMs = start + 89_999L,
                graceMs = 90_000L,
            ),
        )
    }

    @Test
    fun `sustained disconnect after grace stops trip`() {
        val start = 1_000L
        assertTrue(
            EcuTrackingGate.shouldStopForDisconnect(
                disconnectStartedAtMs = start,
                nowMs = start + 90_000L,
                graceMs = 90_000L,
            ),
        )
        assertTrue(
            EcuTrackingGate.shouldStopForDisconnect(
                disconnectStartedAtMs = start,
                nowMs = start + 120_000L,
                graceMs = 90_000L,
            ),
        )
    }

    @Test
    fun `vehicle on ensures start and clears disconnect grace`() {
        val decision = EcuTrackingGate.evaluate(
            vehicleOn = true,
            isTracking = false,
            disconnectStartedAtMs = 50_000L,
            nowMs = 100_000L,
        )
        assertEquals(EcuTrackingAction.EnsureStart, decision.action)
        assertNull(decision.disconnectStartedAtMs)
    }

    @Test
    fun `vehicle on while already tracking still ensures start`() {
        val decision = EcuTrackingGate.evaluate(
            vehicleOn = true,
            isTracking = true,
            disconnectStartedAtMs = null,
            nowMs = 100_000L,
        )
        assertEquals(EcuTrackingAction.EnsureStart, decision.action)
        assertNull(decision.disconnectStartedAtMs)
    }

    @Test
    fun `idle offline without a trip does nothing`() {
        val decision = EcuTrackingGate.evaluate(
            vehicleOn = false,
            isTracking = false,
            disconnectStartedAtMs = 12_000L,
            nowMs = 100_000L,
        )
        assertEquals(EcuTrackingAction.None, decision.action)
        assertNull(decision.disconnectStartedAtMs)
    }

    @Test
    fun `tracking while already offline arms grace without waiting for ecu edge`() {
        // Bug: manual/sticky start with ECU already false never saw a true→false edge.
        val now = 200_000L
        val decision = EcuTrackingGate.evaluate(
            vehicleOn = false,
            isTracking = true,
            disconnectStartedAtMs = null,
            nowMs = now,
        )
        assertEquals(EcuTrackingAction.None, decision.action)
        assertEquals(now, decision.disconnectStartedAtMs)
    }

    @Test
    fun `tracking offline past grace requests stop`() {
        val started = 10_000L
        val decision = EcuTrackingGate.evaluate(
            vehicleOn = false,
            isTracking = true,
            disconnectStartedAtMs = started,
            nowMs = started + 90_000L,
            graceMs = 90_000L,
        )
        assertEquals(EcuTrackingAction.EndTrip, decision.action)
        assertNull(decision.disconnectStartedAtMs)
    }

    @Test
    fun `tracking offline within grace keeps armed timer`() {
        val started = 10_000L
        val decision = EcuTrackingGate.evaluate(
            vehicleOn = false,
            isTracking = true,
            disconnectStartedAtMs = started,
            nowMs = started + 30_000L,
            graceMs = 90_000L,
        )
        assertEquals(EcuTrackingAction.None, decision.action)
        assertEquals(started, decision.disconnectStartedAtMs)
    }

    @Test
    fun `server bind requires vehicle-on flag`() {
        // Flag is VehicleOnPolicy-backed upstream; gate only checks the boolean.
        assertFalse(EcuTrackingGate.shouldBindServerSession(vehicleOn = false))
        assertTrue(EcuTrackingGate.shouldBindServerSession(vehicleOn = true))
    }

    @Test
    fun `manual stop latch holds while the vehicle stays on`() {
        assertEquals(true to null, EcuTrackingGate.manualStopLatch(vehicleOn = true, offSinceMs = null, nowMs = 1_000))
    }

    @Test
    fun `manual stop latch survives a short off blip`() {
        val (held, since) = EcuTrackingGate.manualStopLatch(vehicleOn = false, offSinceMs = null, nowMs = 1_000)
        assertTrue(held)
        assertEquals(1_000L, since)
        // Back on before grace: the off timer restarts from scratch.
        assertEquals(true to null, EcuTrackingGate.manualStopLatch(vehicleOn = true, offSinceMs = since, nowMs = 30_000))
    }

    @Test
    fun `manual stop latch clears after a sustained park`() {
        val graceEnd = 1_000 + EcuTrackingGate.DEFAULT_STOP_GRACE_MS
        assertEquals(false to null, EcuTrackingGate.manualStopLatch(vehicleOn = false, offSinceMs = 1_000, nowMs = graceEnd))
    }
}
