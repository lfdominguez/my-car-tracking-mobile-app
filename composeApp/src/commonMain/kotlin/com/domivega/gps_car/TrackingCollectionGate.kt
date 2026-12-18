package com.domivega.gps_car

/**
 * Pure guards for GPS sample collection / session bind after Stop.
 *
 * Stop must end *new* collection while still allowing backlog upload.
 * In-flight location coroutines capture [epochAtStart]; Stop bumps the live epoch
 * so late work cannot recreate a session or enqueue samples.
 */
object TrackingCollectionGate {
    /**
     * Whether a location coroutine may continue collecting / binding.
     *
     * @param epochAtStart generation captured when the coroutine was scheduled
     * @param currentEpoch live generation (bumped on Stop / before Start)
     * @param isTracking service is in TRACKING (not WAITING)
     * @param sessionId existing session id only — never create one on the collect path
     */
    fun shouldCollect(
        epochAtStart: Long,
        currentEpoch: Long,
        isTracking: Boolean,
        sessionId: String?,
    ): Boolean {
        if (!isTracking) return false
        if (epochAtStart != currentEpoch) return false
        if (sessionId.isNullOrBlank()) return false
        return true
    }

    /**
     * Whether `/start` bind may write a server id into prefs after the network call.
     * Re-check after suspend so Stop during `/start` does not resurrect tracking_id.
     */
    fun shouldCommitBoundSession(
        epochAtStart: Long,
        currentEpoch: Long,
        isTracking: Boolean,
        serverId: String?,
        isUploadable: (String) -> Boolean,
    ): Boolean {
        if (!isTracking) return false
        if (epochAtStart != currentEpoch) return false
        val id = serverId ?: return false
        return isUploadable(id)
    }

    /**
     * `timestamp_start` for a late `/start` bind. The server rejects samples recorded more
     * than a few minutes before the trip's start, so a trip that began offline must be
     * opened at its first queued sample, not at the moment the network came back.
     * Falls back to the in-memory trip start (0 after a process restart), then to now.
     */
    fun sessionStartMs(oldestQueuedMs: Long?, tripStartedAtMs: Long, nowMs: Long): Long {
        val candidate = oldestQueuedMs ?: tripStartedAtMs.takeIf { it > 0 } ?: nowMs
        return minOf(candidate, nowMs)
    }
}
