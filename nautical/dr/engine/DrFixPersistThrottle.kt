package net.osmand.plus.plugins.nautical.dr.engine

/**
 * Throttle for persisting the dead-reckoning fix.
 *
 * The persisted fix only serves crash recovery: restoreState() resumes a
 * session only while DR_START_TIME is within the last five minutes, so
 * writing the fix on every one-second projection iteration adds disk
 * churn without improving recovery. A bounded staleness (default 5 s,
 * about 15 m at 6 kn) is well within the uncertainty of the dead-
 * reckoning estimate itself. Pure logic with no Android dependencies,
 * unit-tested in DrFixPersistThrottleTest.
 */
class DrFixPersistThrottle(
    private val intervalMs: Long = PERSIST_INTERVAL_MS
) {
    private var lastPersistAtMs: Long = Long.MIN_VALUE

    /**
     * True when a fix should be persisted for [nowMs]. Records the
     * decision, so a persist at t keeps suppressing writes until
     * t + intervalMs even if intermediate checks were suppressed.
     */
    fun shouldPersist(nowMs: Long): Boolean {
        if (lastPersistAtMs == Long.MIN_VALUE || nowMs - lastPersistAtMs >= intervalMs) {
            lastPersistAtMs = nowMs
            return true
        }
        return false
    }

    /**
     * Forget the last persist time so the next check persists
     * immediately. Called when a DR session starts so the persisted
     * pair is fresh even after an earlier session throttled recently.
     */
    fun reset() {
        lastPersistAtMs = Long.MIN_VALUE
    }

    companion object {
        const val PERSIST_INTERVAL_MS: Long = 5_000
    }
}
