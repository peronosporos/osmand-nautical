package net.osmand.plus.plugins.nautical.dr.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.time.Duration.Companion.seconds
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.dr.engine.*
import net.osmand.plus.plugins.nautical.repository.SailingPerformanceRepository

import kotlin.math.*
import net.osmand.plus.plugins.nautical.network.LivePerformanceData
import net.osmand.plus.plugins.nautical.utils.LeewayCalculator

/**
 * Projected waypoint milestone for forward dead reckoning with uncertainty radius.
 */
data class DrProjectionPoint(
    val lat: Double,
    val lon: Double,
    val minuteOffset: Int,
    val uncertaintyMeters: Double
)

/**
 * UI State for the Dead Reckoning system.
 */
data class DrUiState(
    val latitude: Double? = null,
    val longitude: Double? = null,
    val source: FixSource = FixSource.GPS,
    val drDurationSeconds: Long = 0,
    val statusResId: Int = R.string.dr_status_gps,
    val lastValidGpsLat: Double? = null,
    val lastValidGpsLon: Double? = null,
    val projectionPoints: List<DrProjectionPoint> = emptyList()
)

/**
 * ViewModel for the Dead Reckoning fallback system.
 * Monitors GPS health and transitions to estimated projections if signal is lost.
 */
class DeadReckoningViewModel(
    app: net.osmand.plus.OsmandApplication,
    private val repository: SailingPerformanceRepository,
) : ViewModel() {

    private val settings = app.settings
    private val _uiState = MutableStateFlow(DrUiState())
    val uiState: StateFlow<DrUiState> = _uiState.asStateFlow()

    private var lastValidGpsFix: DrFix? = null
    private var drStartTime: Long = 0
    private var watchdogJob: Job? = null
    private var projectionJob: Job? = null
    private val fixPersistThrottle = DrFixPersistThrottle()
    private val drElapsedClock = DrElapsedClock()

    init {
        restoreState()
        startWatchdog()
    }

    private fun restoreState() {
        val startTime = settings.NAUTICAL_DR_START_TIME.get()
        // Gate crash recovery on the age of the FRESHEST persisted fix, not
        // on the session age: a DR session older than the window would
        // otherwise lose recovery entirely even though the fix on disk is
        // only seconds old. Fall back to the session start for a persisted
        // fix written before the persist-time preference existed.
        val persistTime = settings.NAUTICAL_DR_LAST_PERSIST_TIME.get().takeIf { it != 0L } ?: startTime
        if ((startTime != 0L) && (System.currentTimeMillis() - persistTime < 300000)) { // 5 mins
            val lat = settings.NAUTICAL_DR_LAST_LAT.get()
            val lon = settings.NAUTICAL_DR_LAST_LON.get()
            if (lat != 0.0 && lon != 0.0) {
                drStartTime = startTime
                lastValidGpsFix = DrFix(lat, lon, persistTime, FixSource.DEAD_RECKONING)
                startDeadReckoning(resuming = true)
            }
        }
    }

    private fun startWatchdog() {
        watchdogJob = repository.livePerformanceData
            .onEach { data ->
                val now = System.currentTimeMillis()
                val lat = data.latitude
                val lon = data.longitude
                
                if ((lat != null) && (lon != null)) {
                    lastValidGpsFix = DrFix(
                        latitude = lat,
                        longitude = lon,
                        timestamp = data.timestamp,
                        source = FixSource.GPS
                    )
                    
                    if (_uiState.value.source == FixSource.DEAD_RECKONING) {
                        stopDeadReckoning()
                    }
                    
                    _uiState.update { 
                        it.copy(
                            latitude = data.latitude,
                            longitude = data.longitude,
                            source = FixSource.GPS,
                            drDurationSeconds = 0,
                            statusResId = R.string.dr_status_gps,
                            lastValidGpsLat = null,
                            lastValidGpsLon = null
                        )
                    }
                } else {
                    // Check for staleness if GPS was active
                    if (_uiState.value.source == FixSource.GPS && 
                        lastValidGpsFix != null && 
                        (now - lastValidGpsFix!!.timestamp > 3000)) {
                        startDeadReckoning()
                    }
                }
            }
            .launchIn(viewModelScope)
            
        // Periodic check in case no data flows at all
        viewModelScope.launch {
            while (isActive) {
                delay(1.seconds)
                val now = System.currentTimeMillis()
                val lastFix = lastValidGpsFix
                if (_uiState.value.source == FixSource.GPS && 
                    lastFix != null && 
                    (now - lastFix.timestamp > 3000)) {
                    startDeadReckoning()
                }
            }
        }
    }

    private fun calculateDrVector(telemetry: LivePerformanceData): Pair<DrVector, Double> {
        val magVar = telemetry.magneticVariation ?: 0.0
        val headingRad = telemetry.headingTrue
            ?: telemetry.headingMagnetic?.let { it + magVar }
            ?: 0.0

        val stw = telemetry.speedThroughWater ?: telemetry.polarSpeed ?: 0.0
        val twaRad = telemetry.windAngleTrueWater ?: telemetry.windAngleApparent ?: 0.0
        val kLeeway = settings.NAUTICAL_LEEWAY_COEFFICIENT.get().toDouble()

        val leewayRad = if (twaRad != 0.0 && stw > 0.05) {
            // E88 (EB12-01/EB12-11): the shared heuristic in LeewayCalculator
            // (the clamp is unified to +/-20 degrees - the pre-E88 local copy
            // clamped to +/-15; the two differ only beyond the old clamp).
            Math.toRadians(LeewayCalculator.calculateWindAngleLeewayDeg(twaRad, stw, kLeeway))
        } else {
            telemetry.leeway ?: 0.0
        }

        val driftMps = telemetry.drift ?: 0.0
        val driftSetRad = telemetry.setTrue ?: 0.0

        val vector = DrVector(
            speedThroughWater = stw,
            headingDegrees = Math.toDegrees(headingRad),
            leewayDegrees = Math.toDegrees(leewayRad),
            driftSpeedMps = driftMps,
            driftSetDegrees = Math.toDegrees(driftSetRad)
        )

        val waterHeading = headingRad + leewayRad
        val uWater = stw * sin(waterHeading)
        val vWater = stw * cos(waterHeading)
        val uTide = driftMps * sin(driftSetRad)
        val vTide = driftMps * cos(driftSetRad)
        val uGround = uWater + uTide
        val vGround = vWater + vTide
        val groundSpeedMps = sqrt(uGround * uGround + vGround * vGround)

        return Pair(vector, groundSpeedMps)
    }

    private fun generateProjections(currentFix: DrFix, vector: DrVector, groundSpeedMps: Double): List<DrProjectionPoint> {
        val baseGpsAccuracy = 10.0
        val intervals = listOf(15, 30, 45, 60)
        return intervals.map { minOffset ->
            val tSeconds = minOffset * 60L
            val projFix = DrProjectionEngine.projectPosition(currentFix, vector, tSeconds)
            val uncertainty = baseGpsAccuracy + (groundSpeedMps * tSeconds * 0.05)
            DrProjectionPoint(
                lat = projFix.latitude,
                lon = projFix.longitude,
                minuteOffset = minOffset,
                uncertaintyMeters = uncertainty
            )
        }
    }

    private fun startDeadReckoning(resuming: Boolean = false) {
        if (projectionJob?.isActive == true && !resuming) return
        
        val initialFix = lastValidGpsFix
        if (!resuming) {
            drStartTime = System.currentTimeMillis()
            settings.NAUTICAL_DR_START_TIME.set(drStartTime)
        }
        // A fresh session persists its first fix immediately even when a
        // previous session throttled its writes recently.
        fixPersistThrottle.reset()
        // Anchor the projection clock so the first step is nominal and
        // later steps advance by the real elapsed wall time. Crash-recovery
        // resume is the one start path where the stale gap IS knowable: the
        // restored fix carries its own persist timestamp, so anchor there
        // and charge the full crash gap on the first step. A plain reset
        // would advance the resumed fix by one nominal second and leave
        // the estimate permanently behind reality by the whole recovery
        // window (up to five minutes at speed).
        val resumeAnchor = if (resuming) lastValidGpsFix?.timestamp else null
        if (resumeAnchor != null) {
            drElapsedClock.anchor(resumeAnchor)
        } else {
            drElapsedClock.reset()
        }
        
        projectionJob?.cancel()
        projectionJob = viewModelScope.launch {
            while (isActive) {
                val lastFix = lastValidGpsFix ?: break
                val telemetry = repository.livePerformanceData.value
                
                val (vector, groundSpeedMps) = calculateDrVector(telemetry)
                
                val now = System.currentTimeMillis()
                
                // Advance by the ACTUAL wall time since the previous step
                // (nominally 1 s at this cadence). A fixed 1 s step per tick
                // would lag arbitrarily behind reality whenever the
                // scheduler throttles this loop; see DrElapsedClock.
                val elapsedSeconds = drElapsedClock.elapsedMs(now, 1000L) / 1000.0

                val estimatedFix = DrProjectionEngine.projectPosition(
                    lastFix = lastFix,
                    vector = vector,
                    elapsedTimeSeconds = elapsedSeconds
                )
                
                // Update our working fix for the next iteration
                lastValidGpsFix = estimatedFix.copy(timestamp = now)
                
                // Persist the estimated fix for crash recovery. Writes are
                // throttled (see DrFixPersistThrottle) and run on
                // Dispatchers.IO: each set() is a synchronous
                // SharedPreferences commit, which must not run on the main
                // thread at projection cadence. The persist time is captured
                // with the fix (not at write time) so restoreState gates on
                // the true age of the persisted pair. The session token
                // check below drops writes from a stopped or superseded
                // session: drStartTime always equals the DR start time
                // persisted for the CURRENT session (set at a fresh start,
                // restored from disk on resume), so without the check a
                // stale in-flight write delayed on Dispatchers.IO (doze,
                // load) could land after the next session's first persist
                // and leave that session's recovery pair pointing at the
                // PREVIOUS session's fix. The residual window (preemption
                // between the check and the three set() calls while a stop
                // interleaves) is the SharedPreferences write primitive
                // itself, the same order as the crash-mid-write tear risk.
                if (fixPersistThrottle.shouldPersist(now)) {
                    val persistLat = estimatedFix.latitude
                    val persistLon = estimatedFix.longitude
                    val sessionToken = drStartTime
                    viewModelScope.launch(Dispatchers.IO) {
                        if (settings.NAUTICAL_DR_START_TIME.get() != sessionToken) return@launch
                        settings.NAUTICAL_DR_LAST_LAT.set(persistLat)
                        settings.NAUTICAL_DR_LAST_LON.set(persistLon)
                        settings.NAUTICAL_DR_LAST_PERSIST_TIME.set(now)
                    }
                }

                val projections = generateProjections(estimatedFix, vector, groundSpeedMps)
                
                _uiState.update { 
                    it.copy(
                        latitude = estimatedFix.latitude,
                        longitude = estimatedFix.longitude,
                        source = FixSource.DEAD_RECKONING,
                        drDurationSeconds = (now - drStartTime) / 1000,
                        statusResId = R.string.dr_status_fallback,
                        lastValidGpsLat = initialFix?.latitude,
                        lastValidGpsLon = initialFix?.longitude,
                        projectionPoints = projections
                    )
                }
                
                delay(1.seconds)
            }
        }
    }

    private fun stopDeadReckoning() {
        projectionJob?.cancel()
        projectionJob = null
        if (settings.NAUTICAL_DR_START_TIME.get() != 0L) {
            settings.NAUTICAL_DR_START_TIME.set(0L)
        }
        if (settings.NAUTICAL_DR_LAST_LAT.get() != 0.0) {
            settings.NAUTICAL_DR_LAST_LAT.set(0.0)
        }
        if (settings.NAUTICAL_DR_LAST_LON.get() != 0.0) {
            settings.NAUTICAL_DR_LAST_LON.set(0.0)
        }
        if (settings.NAUTICAL_DR_LAST_PERSIST_TIME.get() != 0L) {
            settings.NAUTICAL_DR_LAST_PERSIST_TIME.set(0L)
        }
        _uiState.update { it.copy(projectionPoints = emptyList()) }
    }

    fun clear() {
        watchdogJob?.cancel()
        watchdogJob = null
        projectionJob?.cancel()
        projectionJob = null
    }

    override fun onCleared() {
        super.onCleared()
        clear()
    }
}
