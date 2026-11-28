package net.osmand.plus.plugins.nautical.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the manual waypoint-skip bookkeeping of SignalKRouteTracker:
 * the skipped point becomes the last passed waypoint, the queue
 * advances, and route following ends exactly as an arrival at the final
 * waypoint would.
 */
class SignalKRouteTrackerSkipTest {

    private val p0 = 1.0 to 2.0
    private val p1 = 3.0 to 4.0
    private val p2 = 5.0 to 6.0

    @Test
    fun skipWithoutRouteReturnsNullAndTouchesNothing() {
        val tracker = SignalKRouteTracker()

        assertNull(tracker.skipCurrentWaypoint())
        assertNull(tracker.lastWaypointLat)
        assertNull(tracker.lastWaypointLon)
        assertFalse(tracker.isFollowingRoute)
    }

    @Test
    fun skipDropsHeadAndKeepsFollowing() {
        val tracker = SignalKRouteTracker()
        tracker.loadRoute(listOf(p0, p1, p2), 10.0, 20.0)
        assertTrue(tracker.isFollowingRoute)

        val skipped = tracker.skipCurrentWaypoint()

        assertNotNull(skipped)
        assertEquals(p0, skipped)
        // Arrival-style bookkeeping: the skipped point is now the last
        // passed waypoint, not the original route start.
        val lastLat = tracker.lastWaypointLat
        val lastLon = tracker.lastWaypointLon
        assertNotNull(lastLat)
        assertNotNull(lastLon)
        assertEquals(1.0, lastLat!!, 1e-9)
        assertEquals(2.0, lastLon!!, 1e-9)
        assertEquals(p1, tracker.getNextWaypoint())
        assertEquals(listOf(p1, p2), tracker.getRoutePoints())
        assertTrue(tracker.isFollowingRoute)
    }

    @Test
    fun skippingTheFinalWaypointEndsFollowing() {
        val tracker = SignalKRouteTracker()
        tracker.loadRoute(listOf(p0, p1, p2))

        assertEquals(p0, tracker.skipCurrentWaypoint())
        assertTrue(tracker.isFollowingRoute)
        assertEquals(p1, tracker.skipCurrentWaypoint())
        assertTrue(tracker.isFollowingRoute)
        assertEquals(p2, tracker.skipCurrentWaypoint())

        // Mirrors an arrival at the final waypoint: following ends and
        // the queue is empty.
        assertFalse(tracker.isFollowingRoute)
        assertNull(tracker.getNextWaypoint())
        assertTrue(tracker.getRoutePoints().isEmpty())

        // Further skips are honest nulls and keep the bookkeeping.
        assertNull(tracker.skipCurrentWaypoint())
        val lastLat = tracker.lastWaypointLat
        val lastLon = tracker.lastWaypointLon
        assertNotNull(lastLat)
        assertNotNull(lastLon)
        assertEquals(5.0, lastLat!!, 1e-9)
        assertEquals(6.0, lastLon!!, 1e-9)
    }

    @Test
    fun skipAfterClearRouteReturnsNull() {
        val tracker = SignalKRouteTracker()
        tracker.loadRoute(listOf(p0, p1))
        tracker.clearRoute()

        assertNull(tracker.skipCurrentWaypoint())
        assertFalse(tracker.isFollowingRoute)
        assertNull(tracker.lastWaypointLat)
        assertNull(tracker.lastWaypointLon)
    }
}
