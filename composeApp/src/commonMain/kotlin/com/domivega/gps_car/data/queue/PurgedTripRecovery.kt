package com.domivega.gps_car.data.queue

/**
 * What to do with queued rows whose trip the server answered `unknown_tracking_id` for.
 *
 * A trip is recreated at most once: rows rejected under a trip that is itself a recreation
 * are dropped, so a server that keeps refusing cannot make the phone open trip after trip.
 */
object PurgedTripRecovery {
    sealed interface Action {
        /** Already recreated earlier (rows still arriving under the old id): move them over. */
        data class MoveTo(val newId: String) : Action
        /** First rejection: open a new trip at the oldest queued sample and move the rows. */
        data object Recreate : Action
        /** The rejected trip is a recreation itself: give up, as before. */
        data object Drop : Action
    }

    fun decide(knownNewId: String?, rejectedIdIsRecreation: Boolean): Action = when {
        rejectedIdIsRecreation -> Action.Drop
        knownNewId != null -> Action.MoveTo(knownNewId)
        else -> Action.Recreate
    }
}
