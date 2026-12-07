package net.osmand.plus.plugins.nautical.location

import android.location.Location
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import net.osmand.PlatformUtil
import net.osmand.StateChangedListener
import net.osmand.plus.OsmAndLocationProvider
import net.osmand.plus.OsmandApplication
import net.osmand.plus.plugins.nautical.engine.MarineState
import net.osmand.plus.plugins.nautical.engine.SignalKDataBroker
import net.osmand.plus.settings.backend.ApplicationMode
import java.util.concurrent.atomic.AtomicLong

/**
 * Dynamic Signal K location injection with automated battery-saving device GPS detach for Boat mode.
 *
 * Responsibilities:
 * 1. Monitors active ApplicationMode.
 * 2. In Boat mode:
 *    - If Signal K stream contains valid navigation.position within the last 7000ms:
 *      * Suspends device GPS via OsmAndLocationProvider to eliminate battery drain.
 *      * Converts Signal K telemetry into an android.location.Location (provider = "signalk").
 *      * Dispatches location directly into OsmandApplication.getLocationProvider().setLocationFromService(location).
 *    - If Signal K position is unavailable, disconnected, or timed out (>7000ms):
 *      * Re-enable standard device GPS requests automatically.
 * 3. In non-boat profiles:
 *    * Ensures device GPS functions normally and Signal K location injection is completely inactive.
 * 4. Graceful Fallback Watchdog:
 *    * Periodically checks if last Signal K position is >5000ms old and resumes device GPS seamlessly.
 */
class SignalKLocationManager(
    private val app: OsmandApplication,
    private val dataBroker: SignalKDataBroker
) {
    private val log = PlatformUtil.getLog(SignalKLocationManager::class.java)
    private var job: Job? = null
    private var watchdogJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val lastSignalKPositionTimeMs = AtomicLong(0L)
    private val lastLocalReceiptElapsedRealtime = AtomicLong(0L)

    private val modeListener = StateChangedListener<ApplicationMode> { mode ->
        onApplicationModeChanged(mode)
    }

    fun start() {
        if (job != null) return
        log.info("SignalKLocationManager: Starting...")
        app.settings.APPLICATION_MODE.addListener(modeListener)

        job = scope.launch {
            dataBroker.marineState.collectLatest { state ->
                processMarineState(state)
            }
        }

        startWatchdog()
        onApplicationModeChanged(app.settings.APPLICATION_MODE.get())
        if (isBoatMode()) {
            val currentState = dataBroker.marineState.value
            if (currentState.latitude != null && currentState.longitude != null) {
                processMarineState(currentState)
            }
        }
        log.info("SignalKLocationManager: Started.")
    }

    fun stop() {
        log.info("SignalKLocationManager: Stopping...")
        app.settings.APPLICATION_MODE.removeListener(modeListener)
        job?.cancel()
        job = null
        watchdogJob?.cancel()
        watchdogJob = null

        lastLocalReceiptElapsedRealtime.set(0L)
        val hadSignalK = lastSignalKPositionTimeMs.getAndSet(0L) != 0L
        // Ensure device GPS is resumed upon stopping
        app.runInUIThread {
            if (hadSignalK) {
                app.locationProvider.setCustomLocation(null, 0)
            }
            if (app.locationProvider.isDeviceGpsSuspended) {
                app.locationProvider.resumeDeviceGps()
            }
        }
        log.info("SignalKLocationManager: Stopped.")
    }

    private fun isBoatMode(mode: ApplicationMode? = null): Boolean {
        val appMode = mode ?: app.settings.applicationMode
        return appMode == ApplicationMode.BOAT || appMode.isDerivedRoutingFrom(ApplicationMode.BOAT)
    }

    fun hasValidSignalKFix(maxAgeMs: Long = TIMEOUT_MS): Boolean {
        val lastReceipt = lastLocalReceiptElapsedRealtime.get()
        return lastReceipt > 0L && (SystemClock.elapsedRealtime() - lastReceipt) <= maxAgeMs
    }

    private fun onApplicationModeChanged(mode: ApplicationMode) {
        val boat = isBoatMode(mode)
        if (!boat) {
            lastLocalReceiptElapsedRealtime.set(0L)
            val hadSignalK = lastSignalKPositionTimeMs.getAndSet(0L) != 0L
            app.runInUIThread {
                if (hadSignalK) {
                    app.locationProvider.setCustomLocation(null, 0)
                }
                if (app.locationProvider.isDeviceGpsSuspended) {
                    log.info("SignalKLocationManager: Exited Boat profile, strictly resuming device GPS and ignoring Signal K location.")
                    app.locationProvider.resumeDeviceGps()
                }
            }
        } else {
            val currentState = dataBroker.marineState.value
            if (currentState.latitude != null && currentState.longitude != null) {
                processMarineState(currentState)
            } else if (!hasValidSignalKFix(TIMEOUT_MS)) {
                lastLocalReceiptElapsedRealtime.set(0L)
                val hadSignalK = lastSignalKPositionTimeMs.getAndSet(0L) != 0L
                app.runInUIThread {
                    if (hadSignalK) {
                        app.locationProvider.setCustomLocation(null, 0)
                    }
                    if (app.locationProvider.isDeviceGpsSuspended) {
                        app.locationProvider.resumeDeviceGps()
                    }
                }
            }
        }
    }

    private fun processMarineState(state: MarineState) {
        if (!isBoatMode()) {
            lastLocalReceiptElapsedRealtime.set(0L)
            val hadSignalK = lastSignalKPositionTimeMs.getAndSet(0L) != 0L
            if (app.locationProvider.isDeviceGpsSuspended || hadSignalK) {
                app.runInUIThread {
                    if (hadSignalK) {
                        app.locationProvider.setCustomLocation(null, 0)
                    }
                    if (app.locationProvider.isDeviceGpsSuspended) {
                        app.locationProvider.resumeDeviceGps()
                    }
                }
            }
            return
        }

        val lat = state.latitude
        val lon = state.longitude
        if (lat == null || lon == null) return

        if (state.isInternalSensorFallback) {
            // The marine position is the device's own GPS substituted by the
            // engine/broker fallback, not Signal K data: treat it as "no Signal K
            // fix", keep device GPS running and let OsmAnd consume it directly.
            // Without this gate, a partial feed loss (position stale while other
            // paths stay alive) froze the injected position forever with device GPS
            // suspended: the fallback kept stamping fresh timestamps, so this
            // manager never fell back to the (suspended, hence frozen) device GPS.
            lastLocalReceiptElapsedRealtime.set(0L)
            val hadSignalK = lastSignalKPositionTimeMs.getAndSet(0L) != 0L
            app.runInUIThread {
                if (hadSignalK) {
                    app.locationProvider.setCustomLocation(null, 0)
                }
                if (app.locationProvider.isDeviceGpsSuspended) {
                    log.info("SignalKLocationManager: Internal fallback position in stream; resuming device GPS.")
                    app.locationProvider.resumeDeviceGps()
                }
            }
            return
        }

        val localReceiptTime = SystemClock.elapsedRealtime()
        lastLocalReceiptElapsedRealtime.set(localReceiptTime)

        val now = System.currentTimeMillis()
        val posTimestamp = state.timestamps["navigation.position"] ?: state.timeOfPositionFix
        lastSignalKPositionTimeMs.set(now)

        val loc = Location("signalk").apply {
            latitude = lat
            longitude = lon
            time = if (posTimestamp > 0L) posTimestamp else now
            state.speedOverGround?.let { speed = it.toFloat() }
            state.courseOverGroundTrue?.let { bearing = Math.toDegrees(it).toFloat() }
            state.altitude?.let { altitude = it }
            val hdop = state.gnss?.horizontalDilution ?: 1.0
            accuracy = (hdop * 5.0).toFloat().coerceIn(1.0f, 100f)
        }

        val osmandLoc = OsmAndLocationProvider.convertLocation(loc, app)

        app.runInUIThread {
            if (isBoatMode()) {
                if (!app.locationProvider.isDeviceGpsSuspended) {
                    log.info("SignalKLocationManager: Valid Signal K fix received. Suspending device GPS for battery saving.")
                    app.locationProvider.suspendDeviceGps()
                }
                app.locationProvider.setCustomLocation(osmandLoc, TIMEOUT_MS)
                app.locationProvider.setLocationFromService(osmandLoc)
            } else {
                app.locationProvider.setCustomLocation(null, 0)
                if (app.locationProvider.isDeviceGpsSuspended) {
                    app.locationProvider.resumeDeviceGps()
                }
            }
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)
                if (isBoatMode()) {
                    checkFallback(System.currentTimeMillis())
                } else {
                    if (app.locationProvider.isDeviceGpsSuspended) {
                        app.runInUIThread {
                            app.locationProvider.resumeDeviceGps()
                        }
                    }
                }
            }
        }
    }

    private fun checkFallback(now: Long) {
        val lastReceipt = lastLocalReceiptElapsedRealtime.get()
        val elapsed = if (lastReceipt != 0L) SystemClock.elapsedRealtime() - lastReceipt else 0L
        if (elapsed > TIMEOUT_MS && lastReceipt != 0L) {
            lastLocalReceiptElapsedRealtime.set(0L)
            lastSignalKPositionTimeMs.set(0L)
            app.runInUIThread {
                app.locationProvider.setCustomLocation(null, 0)
                if (app.locationProvider.isDeviceGpsSuspended) {
                    log.warn("SignalKLocationManager: Signal K position timed out (${elapsed}ms > ${TIMEOUT_MS}ms). Falling back to device GPS.")
                    app.locationProvider.resumeDeviceGps()
                }
            }
        }
    }

    companion object {
        const val TIMEOUT_MS = 7000L
        private const val WATCHDOG_INTERVAL_MS = 1000L
    }
}
