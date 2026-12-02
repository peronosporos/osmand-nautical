package net.osmand.plus.plugins.nautical.dr.engine

/**
 * Wall-clock anchor for periodic dead-reckoning advance steps.
 *
 * DR projection loops tick at a fixed cadence (500 ms for the broker's
 * auto-DR, 1 s for the view-model projection) but must advance the
 * estimate by the ACTUAL elapsed wall time between ticks. Advancing by a
 * fixed step regardless of tick timing makes the projected position lag
 * arbitrarily behind reality when the scheduler throttles the loop
 * (background, doze, load). The staleness watchdogs elsewhere in the
 * plugin (SailingDataAggregator, TelemetryFilterEngine) already anchor to
 * wall clock; this gives the DR loops the same treatment. Pure logic with
 * no Android dependencies, unit-tested in DrElapsedClockTest.
 */
class DrElapsedClock {
    private var anchorMs: Long = 0L

    /**
     * Milliseconds the estimate should advance for the tick at [nowMs],
     * recording [nowMs] as the new anchor. The first call after
     * construction or [reset] returns [nominalMs]: how long the stale
     * gap before DR started is unknowable, and one nominal step matches
     * the previous fixed-step behavior at that transition. A negative
     * elapsed (system clock stepped back) is clamped to zero.
     */
    fun elapsedMs(nowMs: Long, nominalMs: Long): Long {
        val elapsed = if (anchorMs == 0L) nominalMs else nowMs - anchorMs
        anchorMs = nowMs
        return elapsed.coerceAtLeast(0L)
    }

    /**
     * Drop the anchor so the next [elapsedMs] returns the nominal step.
     * Called whenever DR is not advancing (fresh data flowing, DR
     * disabled) so a later DR episode does not charge the full idle gap.
     */
    fun reset() {
        anchorMs = 0L
    }

    /**
     * Seed the anchor with a KNOWN past instant instead of dropping it,
     * so the next [elapsedMs] returns now - [atMs] (clamped at zero) and
     * the true gap is charged in one step. Used by crash-recovery resume,
     * where the persisted fix carries its own timestamp, so the stale gap
     * before the projection restart IS knowable (unlike a fresh start
     * after stale GPS). An [atMs] of zero behaves like [reset], because
     * zero is the unset-anchor sentinel.
     */
    fun anchor(atMs: Long) {
        anchorMs = atMs
    }
}
