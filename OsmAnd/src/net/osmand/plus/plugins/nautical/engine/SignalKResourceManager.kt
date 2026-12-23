package net.osmand.plus.plugins.nautical.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import retrofit2.Response
import net.osmand.PlatformUtil
import net.osmand.data.LatLon
import net.osmand.data.PointDescription
import net.osmand.plus.OsmandApplication
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.logbook.data.LogbookEntry
import net.osmand.plus.helpers.TargetPointsHelper
import net.osmand.plus.plugins.nautical.network.SignalKResourceResponse
import net.osmand.plus.plugins.nautical.network.SignalKRoute
import net.osmand.plus.plugins.nautical.network.SignalKRouteFeature
import net.osmand.plus.plugins.nautical.network.SignalKLineString
import net.osmand.plus.plugins.nautical.network.SignalKWaypoint
import net.osmand.plus.plugins.nautical.network.SignalKPointFeature
import net.osmand.plus.plugins.nautical.network.SignalKPoint
import net.osmand.plus.plugins.nautical.network.SignalKNote
import net.osmand.plus.plugins.nautical.network.SignalKChecklist
import net.osmand.plus.plugins.nautical.network.SignalKRestService
import net.osmand.plus.plugins.nautical.utils.TemporalUtils
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

/**
 * Syncs Signal K Resources (Waypoints, Notes, Routes) with OsmAnd.
 */
class SignalKResourceManager(
    private val app: OsmandApplication,
    private val scope: CoroutineScope,
) {
    private val log = PlatformUtil.getLog(SignalKResourceManager::class.java)
    private var syncJob: Job? = null

    private val _syncError = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val syncError: kotlinx.coroutines.flow.StateFlow<String?> = _syncError

    private val targetPointListener = TargetPointsHelper.TargetPointChangedListener {
        checkAndSyncActiveRoute()
    }

    // E87 (EB3-14): position keys map to the SET of server waypoint ids created
    // for that position - two server waypoints at the same coordinates no longer
    // lose the first id (its deletion previously never synced), and one local
    // marker removal deletes every server id registered at its position. Honest
    // limit: same-position server waypoints still produce ONE OsmAnd marker
    // (the add path merges by position, an OsmAnd-level behavior).
    private val knownMarkerIdMap = mutableMapOf<Pair<Double, Double>, MutableSet<String>>()

    // Kept as a field so stopSync can unregister it; previously each startSync() call
    // (engine refresh + watchdog restart) stacked another permanent listener.
    private var mapMarkersListener: net.osmand.plus.mapmarkers.MapMarkersHelper.MapMarkerChangedListener? = null

    fun startSync() {
        // Idempotent: unregister listeners from any previous start before re-registering.
        stopSync()
        syncJob?.cancel()
        app.targetPointsHelper.addPointListener(targetPointListener)

        val markersListener = object : net.osmand.plus.mapmarkers.MapMarkersHelper.MapMarkerChangedListener {
            override fun onMapMarkerChanged(marker: net.osmand.plus.mapmarkers.MapMarker) {
                // Only push genuinely new markers; pushing known positions created
                // duplicate waypoints on the server on every rename/selection change.
                val pos = marker.point.latitude to marker.point.longitude
                if (knownMarkerIdMap.containsKey(pos)) return
                scope.launch {
                    pushWaypointToServer(marker.point.latitude, marker.point.longitude, marker.onlyName)?.let { id ->
                        knownMarkerIdMap.getOrPut(pos) { mutableSetOf() }.add(id)
                    }
                }
            }

            override fun onMapMarkersChanged() {
                // TASK-03.6: Detect deletions by comparing local list with last known positions
                val currentMarkers = app.mapMarkersHelper.mapMarkers
                val currentPositions = currentMarkers.asSequence().map { it.point.latitude to it.point.longitude }.toSet()

                val deleted = knownMarkerIdMap.keys.filter { it !in currentPositions }
                deleted.forEach { pos ->
                    knownMarkerIdMap[pos]?.forEach { skId ->
                        log.info("Nautical: Marker at $pos removed locally. Syncing deletion to Signal K.")
                        scope.launch { deleteWaypointFromServer(skId) }
                    }
                    knownMarkerIdMap.remove(pos)
                }
            }
        }
        mapMarkersListener = markersListener
        app.mapMarkersHelper.addListener(markersListener)

        syncJob = scope.launch {
            while (isActive) {
                try {
                    _syncError.value = null
                    syncWaypoints()
                    syncNotes()
                    syncRegions()
                    syncWaterwayClosures()
                    syncAvurnavWarnings()
                    syncChartLocker()
                    syncChecklists()
                    syncRoutes()
                } catch (e: Exception) {
                    _syncError.value = e.message ?: "Resource sync failed"
                    log.error("Resource sync failed: ${e.message}", e)
                }
                delay(60000.milliseconds) // Sync every 60 seconds
            }
        }
    }

    fun stopSync() {
        app.targetPointsHelper.removePointListener(targetPointListener)
        mapMarkersListener?.let { app.mapMarkersHelper.removeListener(it) }
        mapMarkersListener = null
        syncJob?.cancel()
        syncJob = null
    }

    suspend fun refreshAll() {
        syncRoutes()
        syncWaypoints()
        syncNotes()
        syncChecklists()
        syncRegions()
    }

    private fun checkAndSyncActiveRoute() {
        val caps = NauticalPlugin.engine?.capabilityManager?.capabilities?.value
        if (caps?.hasNavicoSync == true) {
            scope.launch {
                uploadActiveRouteToSignalK("OsmAnd-Active-Route")
            }
        }
    }

    private suspend fun syncChartLocker() {
        val service = getRestService() ?: return
        try {
            val response = service.getRegions() // Locker often exposes regions for offline sync
            if (response.isSuccessful) {
                val regions = response.body() ?: return
                // Process locker regions specifically if they have "offline: true" meta
                log.info("Nautical: Syncing with Signal K Chart Locker")
                NauticalPlugin.getInstance()?.safetyManager?.updateSignalKRegions(regions)
            }
        } catch (e: Exception) {
            log.error("Chart Locker sync error: ${e.message}")
        }
    }

    private suspend fun syncRoutes() = withContext(Dispatchers.IO) {
        val service = getRestService() ?: return@withContext
        val response = service.getRoutes()
        if (response.isSuccessful) {
            val routes = response.body() ?: return@withContext
            log.info("Synced ${routes.size} routes from Signal K")
            
            // TASK-03.4: Two-way sync - generate local GPX tracks for server routes
            val gpxDir = app.getAppPath("tracks/signalk")
            if (!gpxDir.exists()) gpxDir.mkdirs()

            routes.forEach { (id, skRoute) ->
                val fileName = "sk_${id.replace(":", "_")}.gpx"
                val file = File(gpxDir, fileName)
                
                // TASK-03.4 FIX: Refresh local GPX only if changed
                val newGpx = net.osmand.shared.gpx.GpxFile("SignalK: ${skRoute.name}")
                val rte = net.osmand.shared.gpx.primitives.Route()
                skRoute.feature.geometry.coordinates.forEach { coord ->
                    val pt = net.osmand.shared.gpx.primitives.WptPt()
                    pt.lon = coord[0]
                    pt.lat = coord[1]
                    rte.points.add(pt)
                }
                newGpx.routes.add(rte)
                
                var shouldUpdate = true
                if (file.exists()) {
                    try {
                        val existing = net.osmand.plus.shared.SharedUtil.loadGpxFile(file.inputStream())
                        if (existing.routes.size == 1 && existing.routes[0].points.size == rte.points.size) {
                             val mismatch = existing.routes[0].points.zip(rte.points).any { (p1, p2) ->
                                 p1.lat != p2.lat || p1.lon != p2.lon
                             }
                             if (!mismatch) shouldUpdate = false
                        }
                    } catch (e: Exception) {
                        log.warn("Failed to parse existing GPX route: ${e.message}", e)
                    }
                }

                if (shouldUpdate) {
                    val kFile = net.osmand.plus.shared.SharedUtil.kFile(file)
                    val error = net.osmand.shared.gpx.GpxUtilities.writeGpxFile(kFile, newGpx)
                    if (error == null) {
                        log.debug("Updated local GPX for SignalK route: ${skRoute.name}")
                    }
                }
            }
        }
    }

    private suspend fun syncChecklists() {
        val service = getRestService() ?: return
        try {
            val response = service.getChecklists()
            if (response.isSuccessful) {
                val checklists = response.body() ?: return
                log.info("Nautical: Synced ${checklists.size} checklists from path ${SignalKPaths.RESOURCES_CHECKLISTS}")
                NauticalPlugin.engine?.dataBroker?.updateState { it.copy(checklists = checklists) }
            }
        } catch (e: Exception) {
            log.error("Failed to sync checklists: ${e.message}")
        }
    }

    suspend fun uploadActiveRouteToSignalK(name: String) = withContext(Dispatchers.IO) {
        val points = mutableListOf<Pair<Double, Double>>()
        val targetPoints = app.targetPointsHelper
        targetPoints.intermediatePointsNavigation.forEach { points.add(it.latitude to it.longitude) }
        targetPoints.pointToNavigate?.let { points.add(it.latitude to it.longitude) }

        if (points.isEmpty()) return@withContext

        try {
            val restService = getRestService() ?: return@withContext
            val coords = points.map { listOf(it.second, it.first) }
            val skRoute = SignalKRoute(
                name = name,
                description = "Exported from OsmAnd Nautical",
                distance = null,
                feature = SignalKRouteFeature(
                    geometry = SignalKLineString(coordinates = coords)
                )
            )

            val response = restService.createRoute(skRoute)
            if (response.isSuccessful) {
                log.info("Route synchronized successfully to Signal K. ID: ${response.body()?.id}")
            }
        } catch (e: Exception) {
            log.error("Error synchronizing route: ${e.message}")
        }
    }

    private suspend fun syncWaypoints() = withContext(Dispatchers.IO) {
        val service = getRestService() ?: return@withContext
        val response = service.getWaypoints()
        if (response.isSuccessful) {
            val waypoints = response.body() ?: return@withContext
            withContext(Dispatchers.Main) {
                updateOsmandMarkers(waypoints)
            }
        }
    }

    private suspend fun syncNotes() = withContext(Dispatchers.IO) {
        val service = getRestService() ?: return@withContext
        val response = service.getNotes()
        if (response.isSuccessful) {
            val notes = response.body() ?: return@withContext
            val repository = NauticalPlugin.getInstance()?.logbookRepository ?: return@withContext
            
            var imported = 0
            notes.forEach { (uuid, note) ->
                // Dedupe: this loop runs every 60 s; never re-insert an already-imported note.
                if (repository.getEntryByUuid(uuid) != null) return@forEach

                // A note without a server position must not fabricate a fix at (0, 0) (Null Island);
                // it also hides a size<2 crash that previously aborted the whole sync cycle.
                val coords = note.position?.coordinates
                if (coords == null || coords.size < 2) {
                    log.warn("SignalK note $uuid has no position; skipped")
                    return@forEach
                }

                // Use the note's own timestamp; fall back to sync time only when absent/unparseable.
                val timestamp = note.timestamp
                    ?.let { TemporalUtils.parseIso8601(it) }
                    ?.takeIf { it > 0 }
                    ?: System.currentTimeMillis()

                val entry = LogbookEntry(
                    timestamp = timestamp,
                    latitude = coords[1],
                    longitude = coords[0],
                    sog = null, cog = null, heading = null,
                    tws = null, twa = null, twd = null,
                    pressure = null, waterDepth = null, waterTemp = null,
                    batteryVoltage = null, engineHours = null,
                    notes = "[SignalK] ${note.title ?: ""}: ${note.description ?: ""}",
                    serverUuid = uuid
                )
                repository.insertEntry(entry)
                imported++
            }

            log.info("Imported $imported new notes from SignalK to Logbook (server reports ${notes.size})")
        }
    }

    private suspend fun syncRegions() {
        val service = getRestService() ?: return
        val response = service.getRegions()
        if (response.isSuccessful) {
            val regions = response.body() ?: return
            log.info("Nautical: Fetched ${regions.size} restricted regions from Signal K")
            // Pass regions to S57 index or safety manager
            NauticalPlugin.getInstance()?.safetyManager?.updateSignalKRegions(regions)
        }
    }

    private suspend fun syncWaterwayClosures() {
        val caps = NauticalPlugin.engine?.capabilityManager?.capabilities?.value
        if (caps?.hasWaterwayAlerts != true) return

        val service = getRestService() ?: return
        try {
            val response = service.getWaterwayClosures()
            if (response.isSuccessful) {
                val closures = response.body() ?: return
                log.info("Nautical: Fetched ${closures.size} waterway closures from Signal K")
                // Mix with other regions for safety checks
                val allRegions = NauticalPlugin.getInstance()?.safetyManager?.getSignalKRegions()?.associateBy { it.toString() }?.toMutableMap() ?: mutableMapOf()
                allRegions.putAll(closures)
                NauticalPlugin.getInstance()?.safetyManager?.updateSignalKRegions(allRegions)
            }
        } catch (e: Exception) {
            log.error("Failed to fetch waterway closures: ${e.message}")
        }
    }

    private suspend fun syncAvurnavWarnings() {
        val service = getRestService() ?: return
        try {
            val response = service.getAvurnavWarnings()
            if (response.isSuccessful) {
                val warnings = response.body() ?: return
                log.info("Nautical: Fetched ${warnings.size} Avurnav warnings from Signal K")
                val allRegions = NauticalPlugin.getInstance()?.safetyManager?.getSignalKRegions()?.associateBy { it.toString() }?.toMutableMap() ?: mutableMapOf()
                allRegions.putAll(warnings)
                NauticalPlugin.getInstance()?.safetyManager?.updateSignalKRegions(allRegions)
            }
        } catch (e: Exception) {
            log.error("Failed to fetch Avurnav warnings: ${e.message}")
        }
    }

    private fun updateOsmandMarkers(waypoints: Map<String, SignalKWaypoint>) {
        val markersHelper = app.getMapMarkersHelper()
        val activeMarkers = markersHelper.mapMarkers
        
        waypoints.forEach { (id, wp) ->
            val lon = wp.feature.geometry.coordinates[0]
            val lat = wp.feature.geometry.coordinates[1]
            val name = wp.name ?: app.getString(net.osmand.plus.R.string.nautical_signalk_waypoint)

            // Register before adding so the change listener treats server markers as known
            // (previously the add fired the listener and pushed a duplicate back to the server).
            knownMarkerIdMap.getOrPut(lat to lon) { mutableSetOf() }.add(id)
            val existing = activeMarkers.find { (it.point.latitude == lat) && (it.point.longitude == lon) }
            if (existing == null) {
                markersHelper.addMapMarker(LatLon(lat, lon), PointDescription(PointDescription.POINT_TYPE_MAP_MARKER, name), name)
            }
        }
    }

    suspend fun pushWaypointToServer(lat: Double, lon: Double, name: String): String? = withContext(Dispatchers.IO) {
        val service = getRestService() ?: return@withContext null
        val wp = SignalKWaypoint(
            name = name,
            description = "Created in OsmAnd",
            feature = SignalKPointFeature(geometry = SignalKPoint(coordinates = listOf(lon, lat)))
        )
        val response = service.createWaypoint(wp)
        if (response.isSuccessful) {
            val id = response.body()?.id
            log.info("Successfully pushed waypoint to Signal K: $id")
            id
        } else null
    }

    suspend fun deleteWaypointFromServer(skId: String) = withContext(Dispatchers.IO) {
        val service = getRestService() ?: return@withContext
        val response = service.deleteWaypoint(skId)
        if (response.isSuccessful) {
            log.info("Successfully deleted waypoint $skId from Signal K")
        }
    }

    suspend fun pushNoteToServer(lat: Double, lon: Double, title: String, text: String, uuid: String? = null) = withContext(Dispatchers.IO) {
        val service = getRestService() ?: return@withContext
        val note = SignalKNote(
            title = title,
            description = text,
            position = SignalKPoint(coordinates = listOf(lon, lat)),
            timestamp = TemporalUtils.formatIso8601(System.currentTimeMillis())
        )
        val response = if (uuid != null) {
            service.updateNote(uuid, note)
        } else {
            service.createNote(note)
        }
        if (response.isSuccessful) {
            if (uuid != null) {
                log.info("Successfully updated note $uuid on Signal K")
            } else {
                @Suppress("UNCHECKED_CAST")
                val res = response as Response<SignalKResourceResponse>
                log.info("Successfully pushed note to Signal K: ${res.body()?.id}")
            }
        }
    }

    suspend fun pushChecklistToServer(id: String, checklist: SignalKChecklist) = withContext(Dispatchers.IO) {
        val service = getRestService() ?: return@withContext
        val response = service.updateChecklist(id, checklist)
        if (response.isSuccessful) {
            log.info("Successfully pushed checklist $id to Signal K")
            syncChecklists() // Snappy UI update
        }
    }

    suspend fun createChecklist(checklist: SignalKChecklist): String? = withContext(Dispatchers.IO) {
        val service = getRestService() ?: return@withContext null
        try {
            val response = service.createChecklist(checklist)
            if (response.isSuccessful) {
                val id = response.body()?.id
                log.info("Successfully created checklist on Signal K: $id")
                syncChecklists()
                id
            } else null
        } catch (e: Exception) {
            log.error("Error creating checklist: ${e.message}")
            null
        }
    }

    suspend fun deleteChecklistFromServer(id: String) = withContext(Dispatchers.IO) {
        val service = getRestService() ?: return@withContext
        try {
            val response = service.deleteChecklist(id)
            if (response.isSuccessful) {
                log.info("Successfully deleted checklist $id from Signal K")
                syncChecklists()
            }
        } catch (e: Exception) {
            log.error("Error deleting checklist $id: ${e.message}")
        }
    }


    private fun getRestService(): SignalKRestService? {
        val plugin = NauticalPlugin.getInstance() ?: return null
        val client = plugin.okHttpClient ?: return null
        val ip = app.settings.NAUTICAL_SERVER_IP.get()
        val port = app.settings.NAUTICAL_SERVER_PORT.get()
        val protocol = if (app.settings.NAUTICAL_USE_SECURE_CONNECTION.get()) "https" else "http"
        return SignalKRestService.create("$protocol://$ip:$port", client)
    }
}
