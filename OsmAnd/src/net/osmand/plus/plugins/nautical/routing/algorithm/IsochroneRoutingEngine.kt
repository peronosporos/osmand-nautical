package net.osmand.plus.plugins.nautical.routing.algorithm

import com.vividsolutions.jts.geom.Coordinate
import com.vividsolutions.jts.geom.Envelope
import com.vividsolutions.jts.geom.GeometryFactory
import kotlinx.coroutines.*
import net.osmand.plus.plugins.nautical.engine.CapabilityManager
import net.osmand.plus.plugins.nautical.grib.parser.GribInterpolationEngine
import net.osmand.plus.plugins.nautical.grib.parser.WindVector
import net.osmand.plus.plugins.nautical.routing.model.IsochroneNode
import net.osmand.plus.plugins.nautical.routing.model.OptimalRouteResult
import net.osmand.plus.plugins.nautical.routing.model.RoutingRequest
import net.osmand.plus.plugins.nautical.routing.model.Waypoint
import net.osmand.plus.plugins.nautical.s57.S57SpatialIndex
import net.osmand.shared.extensions.toRadians
import kotlin.math.*

class IsochroneRoutingEngine(
    private val gribEngine: GribInterpolationEngine,
    private val s57Index: S57SpatialIndex,
    private val safetyChecker: net.osmand.plus.plugins.nautical.hazard.engine.SafetyCorridorChecker,
    private val capabilityManager: CapabilityManager? = null,
    private val vesselDraft: Double = 2.0,
    /**
     * EB1-03 (E43c, approved policy 2): the EXPLICIT fallback wind speed
     * (m/s, direction due east, matching the old hardcoded value) used when
     * no GRIB wind is available at a node. Defaulted so existing callers
     * and the routing test keep the pre-policy behavior; production call
     * sites pass the configured preference, and every use is counted and
     * surfaced through OptimalRouteResult.gribFallbackUses instead of
     * fabricating wind silently.
     */
    private val fallbackWindSpeedMs: Double = DEFAULT_FALLBACK_WIND_SPEED_MS
) {
    private val geometryFactory = GeometryFactory()
    private val reusableCoordinate = Coordinate()
    private val collisionCache = java.util.concurrent.ConcurrentHashMap<Pair<Int, Int>, Boolean>()
    private var landMask: java.util.BitSet? = null
    private var maskEnvelope: Envelope? = null
    private var maskNi: Int = 0
    private val maskResolution = 1000.0 // 0.001 degree resolution

    /** EB1-03: per-run counter of fallback wind uses, reset on each calculateRoute and reported in the result. */
    private var gribFallbackUses = 0

    private fun precomputeLandMask(envelope: Envelope) {
        val ni = ((envelope.width) * maskResolution).toInt() + 1
        val nj = ((envelope.height) * maskResolution).toInt() + 1
        // EB12-09: bound the up-front rasterization cost. Above the cell cap the
        // mask is skipped (and any stale mask cleared): isLandCollision then uses
        // the direct cached spatial queries, which stay correct at the price of
        // per-candidate query latency on very large chart areas.
        if (ni.toLong() * nj.toLong() > MAX_LAND_MASK_CELLS) {
            landMask = null
            maskEnvelope = null
            maskNi = 0
            return
        }
        val mask = java.util.BitSet()
        
        val queryGeo = geometryFactory.toGeometry(envelope)
        val landFeatures = s57Index.queryByAcronym(queryGeo, setOf("LNDARE"))
        val shallowFeatures = s57Index.queryByAcronym(queryGeo, setOf("DEPARE")).filter {
            (it.attributes["DRVAL1"]?.toDoubleOrNull() ?: 0.0) < vesselDraft
        }
        
        val allObstacles = landFeatures + shallowFeatures
        for (feature in allObstacles) {
            for (geo in feature.geometries) {
                val jtsGeo = geo.toJtsGeometry(geometryFactory) ?: continue
                val featEnv = jtsGeo.envelopeInternal
                
                val iMin = maxOf(0, ((featEnv.minX - envelope.minX) * maskResolution).toInt())
                val iMax = minOf(ni - 1, ((featEnv.maxX - envelope.minX) * maskResolution).toInt())
                val jMin = maxOf(0, ((featEnv.minY - envelope.minY) * maskResolution).toInt())
                val jMax = minOf(nj - 1, ((featEnv.maxY - envelope.minY) * maskResolution).toInt())
                
                for (j in jMin..jMax) {
                    for (i in iMin..iMax) {
                        val testLon = envelope.minX + i / maskResolution
                        val testLat = envelope.minY + j / maskResolution
                        reusableCoordinate.x = testLon
                        reusableCoordinate.y = testLat
                        if (jtsGeo.intersects(geometryFactory.createPoint(reusableCoordinate))) {
                            mask.set(j * ni + i)
                        }
                    }
                }
            }
        }
        this.landMask = mask
        this.maskEnvelope = envelope
        this.maskNi = ni
    }

    suspend fun calculateRoute(
        request: RoutingRequest,
        liveSet: Double? = null,
        liveDrift: Double? = null,
        onProgress: ((Int, Int) -> Unit)? = null
    ): OptimalRouteResult? = withContext(Dispatchers.Default) {
        collisionCache.clear() // Item 11: Clear cache on each run
        gribFallbackUses = 0 // EB1-03: fresh counter per run
        val caps = capabilityManager?.capabilities?.value ?: CapabilityManager.ServerCapabilityMap()
        if (caps.hasWingaRouting || caps.hasRouteIq) {
            val serverResult = tryCalculateOnServer(request, caps)
            if (serverResult != null) return@withContext serverResult
        }

        val gribCurrent = gribEngine.getCurrentVector(request.start.latitude, request.start.longitude, request.departureTime)
        var confidence = 1.0
        if (gribCurrent != null && liveSet != null && liveDrift != null) {
            val gribDrift = gribCurrent.speed
            val gribSet = Math.toRadians((atan2(gribCurrent.u, gribCurrent.v) * 180.0 / PI + 360.0) % 360.0)

            val driftDiff: Double = abs(gribDrift - liveDrift)
            var setDiff = abs(gribSet - liveSet)
            if (setDiff > PI) setDiff = 2 * PI - setDiff

            if (driftDiff > 0.5) confidence -= 0.2
            if (setDiff > 30.0.toRadians()) confidence -= 0.3
        }
        val finalConfidence = confidence.coerceIn(0.1, 1.0)

        // 1. Spatial Bounding Box Pre-filter
        val workingEnvelope = Envelope(request.start.longitude, request.destination.longitude, request.start.latitude, request.destination.latitude)
        workingEnvelope.expandBy(0.5) // 0.5 degree buffer
        
        onProgress?.invoke(0, 1)
        precomputeLandMask(workingEnvelope) // Item 13: Precompute mask

        val startNode = IsochroneNode(
            latitude = request.start.latitude,
            longitude = request.start.longitude,
            cumulativeTimeHours = 0.0,
            heading = 0.0,
            parent = null,
            speedThroughWater = 0.0,
            speedOverGround = 0.0
        )

        var currentFrontier = listOf(startNode)
        val timeStepHours = request.timeStepHours
        val maxSteps = (240 / timeStepHours).toInt().coerceIn(24, 500)
        var step = 0

        while (step < maxSteps) {
            onProgress?.invoke(step, maxSteps)
            val candidateNodes = mutableListOf<IsochroneNode>()

            for (node in currentFrontier) {
                val distToDest = distanceNm(node.latitude, node.longitude, request.destination.latitude, request.destination.longitude)
                if (distToDest < TERMINATION_RADIUS_NM) {
                    return@withContext buildResult(node, finalConfidence, request.departureTime)
                }

                for (cogDeg in 0 until 360 step 5) {
                    val cogRad = Math.toRadians(cogDeg.toDouble())
                    val timestamp = request.departureTime + (node.cumulativeTimeHours * 3600000).toLong()
                    // EB1-03 (E43c, policy 2): the old silent fabrication
                    // (hardcoded 5 m/s due east) is now the explicit
                    // CONFIGURED fallback, counted per use and surfaced to
                    // pilot surfaces through OptimalRouteResult.
                    val wind = gribEngine.getWindVector(node.latitude, node.longitude, timestamp)
                        ?: WindVector(fallbackWindSpeedMs, 0.0).also { gribFallbackUses++ }

                    val current = gribEngine.getCurrentVector(node.latitude, node.longitude, timestamp)
                    val vx = current?.u ?: 0.0
                    val vy = current?.v ?: 0.0

                    val w = vx * sin(cogRad) + vy * cos(cogRad)
                    val hSq = ((vx * vx) + (vy * vy)) - (w * w)

                    val bsp = getPolarSpeed(request.polarProfile, wind.speed, cogDeg.toDouble())
                    if ((bsp * bsp) < hSq) continue

                    val sog = w + sqrt((bsp * bsp) - hSq)
                    val hdgRad = atan2(sog * sin(cogRad) - vx, sog * cos(cogRad) - vy)
                    val hdgDeg = (Math.toDegrees(hdgRad) + 360.0) % 360.0

                    // EB12-02: polar tables are defined on TWA vs the HULL (the
                    // heading frame); the COG-frame sample above is only the seed
                    // for the current-triangle solve. One re-sample in the heading
                    // frame removes the first-order error (the drift angle between
                    // COG and heading); the residual second-order term is below
                    // the 5-degree candidate-COG granularity.
                    val bspHull = getPolarSpeed(request.polarProfile, wind.speed, hdgDeg)
                    if ((bspHull * bspHull) < hSq) continue

                    val sogHull = w + sqrt((bspHull * bspHull) - hSq)
                    val hdgRadHull = atan2(sogHull * sin(cogRad) - vx, sogHull * cos(cogRad) - vy)
                    val hdgDegHull = (Math.toDegrees(hdgRadHull) + 360.0) % 360.0

                    val distanceKm = sogHull * 1.852 * timeStepHours
                    val newCoords = calculateDestination(node.latitude, node.longitude, distanceKm, cogDeg.toDouble())

                    // Quick spatial reject
                    if (!workingEnvelope.contains(newCoords.second, newCoords.first)) continue

                    if (isLandCollision(newCoords.first, newCoords.second)) continue

                    val parentTwa = ((node.heading - wind.direction + 540.0) % 360.0) - 180.0
                    val newTwa = ((hdgDegHull - wind.direction + 540.0) % 360.0) - 180.0
                    val isTackTransition = node.parent != null && (parentTwa * newTwa < 0.0)
                    val tackPenaltyHours = if (isTackTransition) 0.0083 else 0.0

                    candidateNodes.add(IsochroneNode(
                        latitude = newCoords.first,
                        longitude = newCoords.second,
                        cumulativeTimeHours = node.cumulativeTimeHours + timeStepHours + tackPenaltyHours,
                        heading = hdgDegHull,
                        parent = node,
                        speedThroughWater = bspHull,
                        speedOverGround = sogHull
                    ))
                }
            }

            // 2. Offload Safety Checks to Background with Chunking
            val validNodes = candidateNodes.asSequence().chunked(100).flatMap { batch ->
                batch.filter { newNode ->
                    val parent = newNode.parent ?: return@filter true
                    !safetyChecker.checkCorridorIntersection(
                        parent.latitude, parent.longitude,
                        newNode.latitude, newNode.longitude
                    )
                }
            }.toList()

            // EB12-10 documented trade-off: the frontier keeps ONE node per
            // 2-degree bearing-from-start sector (a performance bound on the
            // frontier width). Wide-angle routes whose intermediate bearings
            // leave the start-relative sector fan (capes, large detours) can be
            // pruned; a progress-toward-destination pruning is the recorded
            // future improvement (route-quality vs frontier-size trade-off).
            val sectorCount = 180
            val frontierNodes = arrayOfNulls<IsochroneNode>(sectorCount)
            val frontierDists = DoubleArray(sectorCount) { Double.MAX_VALUE }

            for (newNode in validNodes) {
                val sectorAngle = (atan2(newNode.latitude - request.start.latitude, newNode.longitude - request.start.longitude) * 180.0 / PI + 360.0) % 360.0
                val sectorIdx = ((sectorAngle / 2.0).toInt()).coerceIn(0, sectorCount - 1)
                val distToDest = distanceNm(newNode.latitude, newNode.longitude, request.destination.latitude, request.destination.longitude)
                if (distToDest < frontierDists[sectorIdx]) {
                    frontierDists[sectorIdx] = distToDest
                    frontierNodes[sectorIdx] = newNode
                }
            }

            val nextFrontier = frontierNodes.filterNotNull()
            if (nextFrontier.isEmpty()) break
            currentFrontier = nextFrontier
            step++
        }

        null
    }

    private suspend fun tryCalculateOnServer(request: RoutingRequest, caps: CapabilityManager.ServerCapabilityMap): OptimalRouteResult? {
        val plugin = net.osmand.plus.plugins.nautical.NauticalPlugin.getInstance() ?: return null
        val client = plugin.okHttpClient ?: return null
        val ip = plugin.getSettings().NAUTICAL_SERVER_IP.get()
        val port = plugin.getSettings().NAUTICAL_SERVER_PORT.get()
        val protocol = if (plugin.getSettings().NAUTICAL_USE_SECURE_CONNECTION.get()) "https" else "http"
        val rest = net.osmand.plus.plugins.nautical.network.SignalKRestService.create("$protocol://$ip:$port", client) ?: return null

        return try {
            val pluginId = if (caps.hasWingaRouting) "winga-weather-routing" else "signalk-routeiq"
            val body = mapOf(
                "start" to mapOf("lat" to request.start.latitude, "lon" to request.start.longitude),
                "destination" to mapOf("lat" to request.destination.latitude, "lon" to request.destination.longitude),
                "polar" to (request.polarProfile.name ?: "default"),
                "startTime" to request.departureTime
            )

            val response = rest.triggerPluginCalculation(pluginId, body)
            if (response.isSuccessful) {
                val json = response.body() ?: return null
                // Item 9: Basic GeoJSON LineString parsing for server response
                val feature = json["feature"] as? Map<*, *>
                val geometry = feature?.get("geometry") as? Map<*, *>
                val coordinates = geometry?.get("coordinates") as? List<*>
                
                if (coordinates != null && coordinates.isNotEmpty()) {
                    val path = mutableListOf<Waypoint>()
                    for (coord in coordinates) {
                        val c = coord as? List<*> ?: continue
                        if (c.size >= 2) {
                            path.add(Waypoint(c[1] as Double, c[0] as Double))
                        }
                    }
                    
                    val properties = feature.get("properties") as? Map<*, *>
                    val totalTime = (properties?.get("totalTime") as? Number)?.toDouble() ?: (path.size * request.timeStepHours)
                    val totalDist = (properties?.get("totalDistance") as? Number)?.toDouble() ?: 0.0
                    
                    return OptimalRouteResult(
                        path = path,
                        totalTimeHours = totalTime,
                        totalDistanceNm = totalDist,
                        confidenceFactor = 1.0
                    )
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun getPolarSpeed(
        polar: net.osmand.plus.plugins.nautical.network.PolarProfile,
        tws: Double,
        twaIn: Double
    ): Double {
        val speeds = polar.speeds ?: return 1.0 // Use 1.0kn as minimal safety fallback instead of hardcoded 6.0
        val twsList = polar.tws ?: return 1.0
        val twaList = polar.twa ?: return 1.0

        val twa = abs(twaIn) % 180.0 // Polars are symmetric

        // 1. Find TWS indices
        val twsIdx = twsList.zipWithNext().indexOfFirst { (a, b) -> tws in a..b }
        val twaIdx = twaList.zipWithNext().indexOfFirst { (a, b) -> twa in a..b }

        if (twsIdx == -1 || twaIdx == -1) {
            // Out of bounds - use nearest or fallback
            if (tws < twsList.first()) return getPolarSpeed(polar, twsList.first(), twa)
            if (tws > twsList.last()) return getPolarSpeed(polar, twsList.last(), twa)
            // Use the absolute minimum from the polar table if available
            return speeds.flatten().minOrNull()?.coerceAtLeast(1.0) ?: 1.0
        }

        val tws0 = twsList[twsIdx]
        val tws1 = twsList[twsIdx + 1]
        val twa0 = twaList[twaIdx]
        val twa1 = twaList[twaIdx + 1]

        val rTws = (tws - tws0) / (tws1 - tws0)
        val rTwa = (twa - twa0) / (twa1 - twa0)

        val v00 = speeds[twsIdx][twaIdx]
        val v10 = speeds[twsIdx + 1][twaIdx]
        val v01 = speeds[twsIdx][twaIdx + 1]
        val v11 = speeds[twsIdx + 1][twaIdx + 1]

        return v00 * (1 - rTws) * (1 - rTwa) +
                v10 * rTws * (1 - rTwa) +
                v01 * (1 - rTws) * rTwa +
                v11 * rTws * rTwa
    }

    private fun isLandCollision(lat: Double, lon: Double): Boolean {
        // Cache quantized coordinates to reduce S57 spatial queries
        val qKey = Pair((lat * 1000).toInt(), (lon * 1000).toInt())
        collisionCache[qKey]?.let { return it }

        // Fast path: the precomputed obstacle mask (land + shoal DEPARE,
        // sampled at the same 0.001 degree resolution as the cache key)
        // answers obstacle-positive points without a spatial query. A
        // clear cell still falls through to the exact point test, because
        // the sampled mask can miss thin features between cell centers.
        val mask = landMask
        val env = maskEnvelope
        if (mask != null && env != null && maskNi > 0 &&
            lon >= env.minX && lon <= env.maxX && lat >= env.minY && lat <= env.maxY
        ) {
            val i = ((lon - env.minX) * maskResolution).toInt()
            val j = ((lat - env.minY) * maskResolution).toInt()
            if (mask.get(j * maskNi + i)) {
                collisionCache[qKey] = true
                return true
            }
        }

        reusableCoordinate.x = lon
        reusableCoordinate.y = lat
        val queryPoint = geometryFactory.createPoint(reusableCoordinate)
        
        // 1. Land Check
        val landFeatures = s57Index.queryByAcronym(queryPoint, setOf("LNDARE"))
        val isLand = landFeatures.any { feature ->
            feature.geometries.any { geo ->
                geo.toJtsGeometry(geometryFactory)?.intersects(queryPoint) == true
            }
        }
        if (isLand) {
            collisionCache[qKey] = true
            return true
        }

        // 2. Grounding Risk (Depth Area check)
        val depthFeatures = s57Index.queryByAcronym(queryPoint, setOf("DEPARE"))
        val isShallow = depthFeatures.any { feature ->
            val drval1 = feature.attributes["DRVAL1"]?.toDoubleOrNull() ?: 0.0
            if (drval1 < vesselDraft) {
                feature.geometries.any { geo ->
                    geo.toJtsGeometry(geometryFactory)?.intersects(queryPoint) == true
                }
            } else false
        }

        collisionCache[qKey] = isShallow
        return isShallow
    }

    private fun distanceNm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val lat1Rad = Math.toRadians(lat1)
        val lat2Rad = Math.toRadians(lat2)
        val dLatRad = Math.toRadians(lat2 - lat1)
        val dLonRad = Math.toRadians(lon2 - lon1)
        val a = sin(dLatRad / 2).pow(2) + (cos(lat1Rad) * cos(lat2Rad) * sin(dLonRad / 2).pow(2))
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return c * 3440.0
    }

    private fun calculateDestination(latDeg: Double, lonDeg: Double, distanceKm: Double, bearingDeg: Double): Pair<Double, Double> {
        val earthRadiusKm = 6371.0
        val brng = Math.toRadians(bearingDeg)
        val lat1 = Math.toRadians(latDeg)
        val lon1 = Math.toRadians(lonDeg)
        val angularDistance = distanceKm / earthRadiusKm

        val lat2 = asin(sin(lat1) * cos(angularDistance) + cos(lat1) * sin(angularDistance) * cos(brng))
        val lon2 = lon1 + atan2(sin(brng) * sin(angularDistance) * cos(lat1), cos(angularDistance) - sin(lat1) * sin(lat2))

        return Pair(Math.toDegrees(lat2), Math.toDegrees(lon2))
    }

    private fun buildResult(endNode: IsochroneNode, confidence: Double, departureTime: Long): OptimalRouteResult {
        val path = mutableListOf<Waypoint>()
        val legs = mutableListOf<net.osmand.plus.plugins.nautical.routing.model.PassagePlanLeg>()
        var totalDist = 0.0

        val nodes = mutableListOf<IsochroneNode>()
        var curr: IsochroneNode? = endNode
        while (curr != null) {
            nodes.add(0, curr)
            curr = curr.parent
        }

        for ((i, node) in nodes.withIndex()) {
            val wpt = Waypoint(node.latitude, node.longitude)
            path.add(wpt)

            if (i > 0) {
                val prev = nodes[i - 1]
                val dist = distanceNm(prev.latitude, prev.longitude, node.latitude, node.longitude)
                totalDist += dist

                // Real forecast/data attachment per leg (previously the
                // passage-plan UI invented TWA 45, wind 15 kn, a sine-wave
                // depth and left set/drift always null).
                val midLat = (prev.latitude + node.latitude) / 2.0
                val midLon = (prev.longitude + node.longitude) / 2.0
                val midTimestamp = departureTime +
                    (((prev.cumulativeTimeHours + node.cumulativeTimeHours) / 2.0) * 3_600_000.0).toLong()
                val legWind = gribEngine.getWindVector(midLat, midLon, midTimestamp)
                val legCurrent = gribEngine.getCurrentVector(midLat, midLon, midTimestamp)
                val legTwaDeg = legWind?.let { wind ->
                    ((node.heading - wind.direction + 540.0) % 360.0) - 180.0
                }
                legs.add(
                    net.osmand.plus.plugins.nautical.routing.model.PassagePlanLeg(
                        legNumber = i,
                        from = Waypoint(prev.latitude, prev.longitude),
                        to = wpt,
                        distanceNm = dist,
                        courseToSteerDeg = node.heading,
                        expectedSetDeg = legCurrent?.let { c ->
                            (Math.toDegrees(atan2(c.u, c.v)) + 360.0) % 360.0
                        },
                        expectedDriftKn = legCurrent?.let { c -> c.speed * 1.94384 },
                        speedOverGroundKn = node.speedOverGround,
                        eteHours = node.cumulativeTimeHours - prev.cumulativeTimeHours,
                        windSpeedMs = legWind?.speed,
                        windAngleRad = legTwaDeg?.let { PI * it / 180.0 },
                        minDepthMeters = sampleMinDepth(prev.latitude, prev.longitude, node.latitude, node.longitude),
                    ),
                )
            }
        }

        return OptimalRouteResult(
            path = path,
            totalTimeHours = endNode.cumulativeTimeHours,
            totalDistanceNm = totalDist,
            legs = legs,
            confidenceFactor = confidence,
            gribFallbackUses = gribFallbackUses
        )
    }

    companion object {
        const val DEFAULT_FALLBACK_WIND_SPEED_MS = 5.0

        /**
         * EB12-04: the isochrone propagation stops when a frontier node is within
         * this radius of the destination; the final approach is handed to the
         * helmsman (the plan's last computed waypoint can be up to 5 NM short).
         * Surfacing this in the plan UI needs a new string (recorded as a user
         * pick); the semantics are pinned here.
         */
        const val TERMINATION_RADIUS_NM = 5.0

        /**
         * EB12-09: upper bound on land-mask cells (0.001 deg resolution). Above
         * the cap the mask build is skipped entirely and isLandCollision uses
         * the direct cached spatial queries (correct, only slower).
         */
        const val MAX_LAND_MASK_CELLS = 4_000_000L
    }

    /**
     * Minimum chart depth along the leg, sampled from real S-57 DEPARE depth
     * areas (DRVAL1 of the enclosing area at each sample point). Returns null
     * when no depth area covers any sample, i.e. no depth data for the leg.
     */
    private fun sampleMinDepth(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double? {
        val distNmVal = distanceNm(lat1, lon1, lat2, lon2)
        val samples = (distNmVal / 0.1).toInt().coerceIn(2, 40) // ~100 m spacing
        var minDepth: Double? = null
        val point = Coordinate()
        for (s in 0..samples) {
            val f = s.toDouble() / samples
            point.x = lon1 + (lon2 - lon1) * f
            point.y = lat1 + (lat2 - lat1) * f
            val queryPoint = geometryFactory.createPoint(point)
            val depthFeatures = s57Index.queryByAcronym(queryPoint, setOf("DEPARE"))
            for (feature in depthFeatures) {
                val drval1 = feature.attributes["DRVAL1"]?.toDoubleOrNull() ?: continue
                val inside = feature.geometries.any { geo ->
                    geo.toJtsGeometry(geometryFactory)?.intersects(queryPoint) == true
                }
                if (inside) {
                    minDepth = if (minDepth == null) drval1 else minOf(minDepth, drval1)
                }
            }
        }
        return minDepth
    }
}
