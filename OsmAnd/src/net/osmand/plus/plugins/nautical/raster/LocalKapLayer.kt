package net.osmand.plus.plugins.nautical.raster

import android.graphics.*
import net.osmand.data.QuadRect
import net.osmand.data.RotatedTileBox
import net.osmand.plus.activities.MapActivity
import net.osmand.plus.views.layers.base.OsmandMapLayer
import net.osmand.plus.plugins.nautical.NauticalPlugin
import kotlinx.coroutines.*
import java.io.File
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.tan

/**
 * Renders KAP (BSB) chart imports as georeferenced overview overlays
 * (EB8-04). Charts were previously indexed and listed but never
 * drawn: the raster payload was never decoded. This layer decodes
 * each chart once on Dispatchers.IO through KapImageDecoder (a
 * faithful port of GDAL's BSB reader) into a memory-bounded
 * overview bitmap, then draws it as a ground overlay anchored by the
 * header's REF calibration points: a 1D least-squares fit maps pixel
 * x to longitude and pixel y to spherical Mercator y, the same
 * linear-in-Mercator assumption GDAL derives for BSB charts.
 *
 * The overview is drawn with the shared raster paint chain: opacity,
 * the night-vision filter and the blend modes of the raster settings
 * control sheet, exactly like the MBTiles layer. Since E59 map
 * rotation is compensated exactly: when tileBox.rotate != 0 the
 * canvas is rotated around the view center and the overlay anchors
 * through the NoRot pixel accessors, so the chart rotates with the
 * map instead of shearing.
 *
 * Honest limitations, deliberate: overview quality only (a single
 * sampled image per chart, no per-zoom tiles; zooming in shows
 * upscaled pixels); spherical Mercator
 * assumed (charts on other projections or with a non-zero latitude
 * of origin are approximated); no datum shift (charts render in
 * their header datum as if WGS84); charts without at least two REF
 * points or with an undecodable raster are skipped with a log line
 * and not retried until the source set changes; overview memory is
 * bounded (at most MAX_CACHED_OVERVIEWS sampled bitmaps, each sized
 * from the app heap). Failed decodes are not retried until
 * updateSources() sees a file-set change.
 *
 * Registered by SailingMapLayerController at Z 1.10f behind
 * NAUTICAL_SHOW_RASTER_CHARTS, the same toggle the raster settings
 * control sheet drives.
 */
class LocalKapLayer(private val mapActivity: MapActivity) : OsmandMapLayer(mapActivity) {

    private val app = mapActivity.app
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val inFlightRequests = mutableSetOf<String>()
    private val failedDecodes = mutableSetOf<String>()

    private class KapGeoRef(
        val lonPerPx: Double,
        val lonAtX0: Double,
        val mercPerPx: Double,
        val mercAtY0: Double
    ) {
        fun lonAt(x: Double): Double = lonAtX0 + lonPerPx * x
        fun latAt(y: Double): Double {
            val m = mercAtY0 + mercPerPx * y
            return Math.toDegrees(2.0 * atan(exp(m)) - PI / 2.0)
        }
    }

    private class KapChart(
        val file: File,
        val bounds: QuadRect?,
        val refPoints: List<KapChartParser.KapRefPoint>,
        val geo: KapGeoRef?
    )

    // Chart file name -> parsed chart; rebuilt by updateSources() after
    // every import or delete, and once lazily on the first draw so
    // charts imported before this layer existed still render.
    @Volatile private var sources: Map<String, KapChart> = emptyMap()
    @Volatile private var sourcesSignature: String? = null
    @Volatile private var sourcesResolved = false

    // Overview bitmaps, LRU-bounded count-wise; bitmaps are owned by
    // the map and never recycled (same rule as the tile caches).
    private val overviewCache =
        object : LinkedHashMap<String, KapImageDecoder.KapOverview>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, KapImageDecoder.KapOverview>): Boolean {
                return size > MAX_CACHED_OVERVIEWS
            }
        }

    // Overview sampling target: 1/128 of the app heap expressed in
    // pixels, clamped to [250k, 1.5M]; at most 3 overviews are held,
    // so the layer stays within roughly 2.3% of the heap.
    private val targetOverviewPixels = (Runtime.getRuntime().maxMemory() / 128L / 4L)
        .toInt().coerceIn(250_000, 1_500_000)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        alpha = 255
    }

    private val drawRect = RectF()
    private var lastNightVision = false

    override fun destroyLayer() {
        scope.cancel()
        overviewCache.clear()
        sources = emptyMap()
        super.destroyLayer()
    }

    override fun drawInScreenPixels(): Boolean = false

    override fun onDraw(canvas: Canvas, tileBox: RotatedTileBox, settings: DrawSettings) {
        if (!sourcesResolved) {
            sourcesResolved = true
            updateSources()
        }
        if (sources.isEmpty()) return

        val opacity = app.settings.NAUTICAL_RASTER_CHARTS_OPACITY.get()
        paint.alpha = opacity

        val isNightVision = NauticalPlugin.isNightVision(app)
        if (isNightVision != lastNightVision) {
            paint.colorFilter = if (isNightVision) NauticalPlugin.NIGHT_VISION_FILTER else null
            lastNightVision = isNightVision
        }

        // Blend mode (normal/multiply/overlay) persisted from the raster
        // control sheet; overlay requires API 29+ and degrades to normal.
        paint.xfermode = when (app.settings.NAUTICAL_RASTER_CHARTS_BLEND.get()) {
            1 -> PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
            2 -> if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                PorterDuffXfermode(PorterDuff.Mode.OVERLAY)
            } else null
            else -> null
        }

        val view = tileBox.latLonBounds ?: return
        // Rotate the canvas by the map's rotation so the overlays rotate
        // with the map; drawChart anchors through the NoRot pixel
        // accessors (E59). At rotate == 0 this is a no-op and the drawing
        // is identical to the pre-E59 behavior.
        val rotate = tileBox.rotate
        if (rotate != 0f) {
            canvas.save()
            canvas.rotate(rotate, tileBox.centerPixelX.toFloat(), tileBox.centerPixelY.toFloat())
        }
        for ((name, chart) in sources) {
            drawChart(canvas, tileBox, view, name, chart)
        }
        if (rotate != 0f) {
            canvas.restore()
        }
    }

    /**
     * Rebuilds the chart set from the imported-chart directory.
     * Called by MarineRasterManagerFragment after every import and
     * delete; overview bitmaps and decode-failure marks are cleared
     * whenever the set changes so a deleted or replaced chart stops
     * rendering and a replaced one re-decodes. The name+mtime+length
     * signature also catches a delete-then-reimport under the same
     * file name. Headers that fail to parse are skipped (the importer
     * already validated them at import time).
     */
    fun updateSources() {
        val importer = MarineRasterImporter(app)
        val files = importer.getImportedCharts().filter {
            it.extension.equals("kap", ignoreCase = true)
        }
        val signature = files.joinToString("|") {
            it.name + ":" + it.lastModified() + ":" + it.length()
        }
        if (signature == sourcesSignature) return
        sourcesSignature = signature
        synchronized(inFlightRequests) {
            inFlightRequests.clear()
            failedDecodes.clear()
            overviewCache.clear()
        }
        val parser = KapChartParser()
        val newSources = mutableMapOf<String, KapChart>()
        for (file in files) {
            val metadata = parser.parseHeader(file) ?: continue
            newSources[file.name] = KapChart(
                file,
                metadata.bounds,
                metadata.refPoints,
                fitGeo(metadata.refPoints)
            )
        }
        sources = newSources
        mapActivity.mapView.refreshMap()
    }

    private fun drawChart(
        canvas: Canvas,
        tileBox: RotatedTileBox,
        view: QuadRect,
        name: String,
        chart: KapChart
    ) {
        val geo = chart.geo ?: return
        val bounds = chart.bounds ?: return
        // QuadRect: left=minLon, top=maxLat, right=maxLon, bottom=minLat.
        if (bounds.left > view.right || bounds.right < view.left ||
            bounds.top < view.bottom || bounds.bottom > view.top
        ) return

        val overview = overviewCache[name]
        if (overview == null) {
            requestDecode(name, chart)
            return
        }

        // Anchor the overview between the pixel (0,0) and (w,h)
        // corners through the REF fit, in unrotated map pixels; the
        // canvas has been rotated by onDraw, so the overlay rotates
        // with the map instead of shearing (E59).
        val tlLon = geo.lonAt(0.0)
        val tlLat = geo.latAt(0.0)
        val brLon = geo.lonAt(overview.width.toDouble())
        val brLat = geo.latAt(overview.height.toDouble())
        val left = tileBox.getPixXFromLonNoRot(tlLon).toFloat()
        val top = tileBox.getPixYFromLatNoRot(tlLat).toFloat()
        val right = tileBox.getPixXFromLonNoRot(brLon).toFloat()
        val bottom = tileBox.getPixYFromLatNoRot(brLat).toFloat()
        if (right <= left || bottom <= top) return

        drawRect.set(left, top, right, bottom)
        canvas.drawBitmap(overview.bitmap, null, drawRect, paint)
    }

    private fun requestDecode(name: String, chart: KapChart) {
        synchronized(inFlightRequests) {
            if (inFlightRequests.contains(name) || failedDecodes.contains(name)) return
            inFlightRequests.add(name)
        }

        scope.launch(Dispatchers.IO) {
            try {
                val overview = KapImageDecoder(chart.file).decodeOverview(targetOverviewPixels)
                withContext(Dispatchers.Main) {
                    if (overview != null) {
                        overviewCache[name] = overview
                        mapActivity.mapView.refreshMap()
                    } else {
                        failedDecodes.add(name)
                    }
                }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    failedDecodes.add(name)
                }
            } finally {
                synchronized(inFlightRequests) {
                    inFlightRequests.remove(name)
                }
            }
        }
    }

    /**
     * 1D least-squares fit of pixel x to longitude and pixel y to
     * spherical Mercator y, per GDAL's linear-in-Mercator derivation
     * for BSB charts. Returns null when fewer than two REF points
     * exist or the points are degenerate (all on one pixel row or
     * column): such charts are not renderable honestly.
     */
    private fun fitGeo(refPoints: List<KapChartParser.KapRefPoint>): KapGeoRef? {
        if (refPoints.size < 2) return null
        val lonFit = fitLinear(refPoints.map { it.x }, refPoints.map { it.lon }) ?: return null
        val mercFit = fitLinear(
            refPoints.map { it.y },
            refPoints.map { mercYOf(it.lat) }
        ) ?: return null
        return KapGeoRef(lonFit.first, lonFit.second, mercFit.first, mercFit.second)
    }

    // Returns (slope, intercept) or null on a degenerate spread.
    private fun fitLinear(xs: List<Double>, ys: List<Double>): Pair<Double, Double>? {
        val n = xs.size
        val mx = xs.sum() / n
        val my = ys.sum() / n
        var sxx = 0.0
        var sxy = 0.0
        for (i in xs.indices) {
            val dx = xs[i] - mx
            sxx += dx * dx
            sxy += dx * (ys[i] - my)
        }
        if (sxx <= 0.0) return null
        val slope = sxy / sxx
        return slope to (my - slope * mx)
    }

    private fun mercYOf(lat: Double): Double =
        ln(tan(PI / 4.0 + Math.toRadians(lat) / 2.0))

    companion object {
        private const val MAX_CACHED_OVERVIEWS = 3
    }
}
