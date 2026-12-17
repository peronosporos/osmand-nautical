package net.osmand.plus.plugins.nautical.di

import net.osmand.plus.plugins.nautical.repository.SailingPerformanceRepository
import net.osmand.plus.plugins.nautical.grib.repository.GribRepository
import net.osmand.plus.plugins.nautical.tide.engine.TideCalculationEngine
import net.osmand.plus.plugins.nautical.tide.parser.HarmonicDataParser
import okhttp3.OkHttpClient
import kotlinx.coroutines.*
import net.osmand.PlatformUtil
import net.osmand.plus.OsmandApplication
import net.osmand.plus.plugins.nautical.engine.SignalKDataBroker
import net.osmand.plus.plugins.nautical.engine.AutopilotController
import net.osmand.plus.plugins.nautical.engine.EnvironmentalFilterService
import net.osmand.plus.plugins.nautical.nmea.multiplexer.DirectNmeaMultiplexer
import net.osmand.plus.plugins.nautical.service.SailingDataAggregator
import net.osmand.plus.plugins.nautical.hazard.data.NavtexRepository
import net.osmand.plus.plugins.nautical.replay.NmeaReplayManager

/**
 * Dependency assembly module for sailing performance features.
 * Enforces strict lifecycle boundaries via initialize() and teardown().
 */
object SailingDependencyContainer {
    private val log = PlatformUtil.getLog(SailingDependencyContainer::class.java)
    
    private var containerScope: CoroutineScope? = null
    
    private var _okHttpClient: OkHttpClient? = null
    val okHttpClient: OkHttpClient
        get() = _okHttpClient ?: throw IllegalStateException("Nautical dependencies not initialized")

    // internal set: production code initializes it through initialize(); JVM
    // unit tests in this module inject a fake repository for the view models.
    var performanceRepository: SailingPerformanceRepository? = null
        internal set

    var gribRepository: GribRepository? = null
        private set

    var tideParser: HarmonicDataParser? = null
        private set

    var tideEngine: TideCalculationEngine? = null
        private set

    var environmentalFilterService: EnvironmentalFilterService? = null
        private set

    var recoveryEngine: net.osmand.plus.plugins.nautical.engine.AbortRecoveryEngine? = null
        private set

    private var _nmeaMultiplexer: DirectNmeaMultiplexer? = null
    val nmeaMultiplexer: DirectNmeaMultiplexer?
        get() = _nmeaMultiplexer

    // EB13-01 wiring: the aggregator was previously a local variable in
    // initialize(), reachable only through the multiplexer, so its
    // arbitration record could never be collected by any display. The
    // multiplexer writes into this instance; UI readers collect
    // sailingDataAggregator?.aggregatedData. Null until initialize() runs
    // (and after teardown()), which callers must treat as "no sailing
    // data source" rather than fabricating values.
    private var _sailingDataAggregator: SailingDataAggregator? = null
    val sailingDataAggregator: SailingDataAggregator?
        get() = _sailingDataAggregator

    // Single shared NAVTEX repository. It was previously constructed in
    // four places (container initialize(), NauticalPlugin.updateNmeaSource,
    // NauticalUiOverlayManager.initNavtexSystem and the NavtexViewModel
    // default parameter); every instance owns a private StateFlow with no
    // cross-instance notification, so bulletins persisted by the multiplexer
    // never reached the UI flows until a restart. All construction sites
    // must go through getNavtexRepository().
    private var _navtexRepository: NavtexRepository? = null

    /**
     * The one NAVTEX repository for the process: the multiplexer writer and
     * every UI reader must observe the same instance, or persisted
     * bulletins never surface in the HUD, list or map layer.
     */
    @Synchronized
    fun getNavtexRepository(app: OsmandApplication): NavtexRepository {
        _navtexRepository?.let { return it }
        val repo = NavtexRepository(app)
        _navtexRepository = repo
        return repo
    }

    /**
     * Test seam for JVM unit tests. Production code must use
     * getNavtexRepository(); tests reset it to null in @After so the
     * singleton does not leak across test classes.
     */
    fun setNavtexRepositoryForTesting(repo: NavtexRepository?) {
        _navtexRepository = repo
    }

    /**
     * Test seam for JVM unit tests: lets a test inject its own multiplexer
     * instance so sentence routing through the container can be exercised
     * without the full plugin initialization. Production code must keep
     * using initialize(), which builds and owns the real multiplexer.
     */
    fun setNmeaMultiplexer(multiplexer: DirectNmeaMultiplexer?) {
        _nmeaMultiplexer = multiplexer
    }

    var replayManager: NmeaReplayManager? = null
        private set

    fun initialize(app: OsmandApplication, broker: SignalKDataBroker, autopilot: AutopilotController, client: OkHttpClient) {
        log.info("Initializing SailingDependencyContainer")

        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + CoroutineExceptionHandler { _, throwable ->
            log.error("Container Scope Error: ${throwable.message}", throwable)
        })
        containerScope = scope

        _okHttpClient = client

        val serverIp = app.settings.NAUTICAL_SERVER_IP.get()
        if (serverIp.isNotEmpty()) {
            // Mirror AutopilotController.buildVesselUrl(): honor the secure-connection
            // setting, otherwise polar REST fetches go to http:// against an
            // https-only server and fail (or silently downgrade).
            val protocol = if (app.settings.NAUTICAL_USE_SECURE_CONNECTION.get()) "https" else "http"
            val baseUrl = "$protocol://$serverIp:${app.settings.NAUTICAL_SERVER_PORT.get()}"
            performanceRepository = SailingPerformanceRepository(broker, okHttpClient, baseUrl)
        } else {
            log.warn("Nautical server IP is not configured, skipping SailingPerformanceRepository initialization")
        }
        gribRepository = GribRepository().also { repo ->
            // EB1-04 (E43c, approved pick "wire it"): the query-throttle
            // toggle now actually drives the repository's isThrottled LRU
            // (previously set by nobody). Initial sync plus a live settings
            // listener; the toggle UI lives in the GRIB manager sheet.
            val throttlePref = app.settings.getCustomRenderProperty(
                net.osmand.plus.plugins.nautical.grib.repository.GribRepository.GRIB_THROTTLE_PROP, "false"
            )
            repo.isThrottled = throttlePref.get().toBoolean()
            throttlePref.addListener { enabled -> repo.isThrottled = enabled.toBoolean() }
        }
        tideParser = HarmonicDataParser()
        tideEngine = TideCalculationEngine()
        environmentalFilterService = EnvironmentalFilterService(broker, autopilot)
        recoveryEngine = net.osmand.plus.plugins.nautical.engine.AbortRecoveryEngine(app, autopilot)

        // Load offline tide harmonics in background
        scope.launch(Dispatchers.IO) {
            val file = java.io.File(app.filesDir, "tides/harmonics.txt")
            if (file.exists()) {
                try {
                    file.inputStream().use { tideParser?.parse(it) }
                    log.info("Nautical: Loaded ${tideParser?.getStations()?.size} offline tide stations")
                } catch (e: Exception) {
                    log.error("Nautical: Failed to load offline harmonics: ${e.message}")
                }
            }
        }

        val navtexRepo = getNavtexRepository(app)
        val aggregator = SailingDataAggregator()
        _sailingDataAggregator = aggregator
        val multiplexer = DirectNmeaMultiplexer(app, aggregator, scope, navtexRepo = navtexRepo)
        _nmeaMultiplexer = multiplexer
        replayManager = NmeaReplayManager(app, scope, multiplexer)
    }

    fun setOkHttpClient(client: OkHttpClient) {
        _okHttpClient = client
    }

    fun teardown() {
        log.info("Tearing down SailingDependencyContainer")
        
        replayManager?.close()
        replayManager = null
        
        _nmeaMultiplexer?.stopAll()
        _nmeaMultiplexer = null
        // EB13-01 lifecycle honesty: nothing ever stopped the aggregator's
        // 1 Hz staleness watchdog, so every teardown/reinit cycle leaked a
        // live watchdog scope that kept nulling its own record. The writer
        // (multiplexer) is already stopped above.
        _sailingDataAggregator?.stop()
        _sailingDataAggregator = null
        // NOTE: _navtexRepository is deliberately NOT cleared here. A new
        // multiplexer is not created by teardown, so a stale writer can only
        // exist if the caller never re-runs initialize(); clearing the cache
        // would instead guarantee a split brain (a fresh repository for new
        // readers while a still-alive multiplexer keeps writing into the
        // old one).
        
        containerScope?.cancel()
        containerScope = null
        
        performanceRepository?.disconnect()
        performanceRepository = null
        
        gribRepository?.cleanup()
        gribRepository = null
        
        tideParser = null
        tideEngine = null
        environmentalFilterService = null

        _okHttpClient = null
    }

    // Legacy support for DirectNmeaMultiplexer access if needed before full refactor
    fun getNmeaMultiplexer(app: OsmandApplication, scope: CoroutineScope? = null, navtexRepo: NavtexRepository? = null): DirectNmeaMultiplexer {
        _nmeaMultiplexer?.let { return it }
        // This instance is NOT cached: transports started on it stay invisible to every
        // consumer that reads SailingDependencyContainer.nmeaMultiplexer. Warn loudly
        // because it normally means initialize() has not run (or teardown() did).
        log.warn("getNmeaMultiplexer called before initialize(): creating an UNCACHED multiplexer; NMEA transports started on it will be invisible to other components.")
        return DirectNmeaMultiplexer(app, SailingDataAggregator(), scope ?: CoroutineScope(Dispatchers.Default), navtexRepo = navtexRepo)
    }
}
