package com.domivega.gps_car.data.queue

import com.domivega.gps_car.network.Sample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class SampleQueueJsonTest {

    private fun roundTrip(sample: Sample): Pair<String, Sample> {
        val stored = sampleQueueJson.encodeToString(Sample.serializer(), sample)
        return stored to sampleQueueJson.decodeFromString(Sample.serializer(), stored)
    }

    @Test
    fun `unread rpm and speed stay null through the queue`() {
        val (stored, back) = roundTrip(Sample(trackingId = "t", recordedAt = 1L))
        assertFalse(stored.contains("vehicle_engine_rpm"))
        assertFalse(stored.contains("vehicle_speed_kph"))
        assertNull(back.vehicleEngineRpm)
        assertNull(back.vehicleSpeedKph)
    }

    @Test
    fun `a real zero survives the queue as zero`() {
        // Parked hybrid / EV with the system on: RPM 0 is a valid reading.
        val (_, back) = roundTrip(
            Sample(trackingId = "t", recordedAt = 1L, vehicleEngineRpm = 0.0, vehicleSpeedKph = 0.0),
        )
        assertEquals(0.0, back.vehicleEngineRpm!!, 0.0)
        assertEquals(0.0, back.vehicleSpeedKph!!, 0.0)
    }
}
