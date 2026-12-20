package net.osmand.plus.plugins.nautical.raster

import android.graphics.*
import net.osmand.data.RotatedTileBox
import net.osmand.plus.activities.MapActivity
import net.osmand.plus.views.layers.base.OsmandMapLayer
import net.osmand.plus.plugins.nautical.NauticalPlugin
import kotlinx.coroutines.*
import kotlin.math.*

/**
 * Renders MBTiles chart archives imported as local files (EB8-09).
 *
 * Root cause fixed: the core tile render path only calls
 * ITileSource.getBytes for SQLiteTileSource instances; every other
 * source is read as tile files from the global tiles directory that
 * nothing writes, and MapTileLayer only requests tiles when
 * imgExist || useInternet, both false for MBTilesTileSource. The old
 * MarineRasterMapLayer therefore never drew a single MBTiles tile and
 * is retired together with RasterChartManager; this layer renders the
 * same imported .mbtiles files through the proven
 * LocalPmtilesLayer pattern instead: per-chart MBTilesTileSource
 * instances (the TMS row inversion happens inside getBytes),
 * synchronous SQLite reads on Dispatchers.IO, a decoded-bitmap
 * LruCache, parent-tile quadrant fallback, the shared raster opacity
 * setting, the night-vision filter, and the blend modes the raster
 * settings control sheet promises (multiply, and overlay on API 29+).
 *
 * Unlike the sibling PMTiles layers, fetches are zoom-gated against
 * the archive's min/maxzoom so tiles below the range never launch
 * per-frame SQLite queries; above maxZoom the E60 overzoom path
 * fetches the archive's deepest tile covering the position (guarded
 * by the same in-flight checks) and the quadrant chain renders it.
 *
 * Since E59 map rotation is compensated exactly: when
 * tileBox.rotate != 0 the canvas is rotated around the view center
 * and tile rects are computed through the NoRot pixel accessors, so
 * the archive rotates with the map instead of shearing.
 *
 * Since E60 overzoom is synthesized: above the archive's maxZoom the
 * fetch path retries at the archive's deepest tile covering the tile
 * position, and the draw path renders the matching quadrant of the
 * nearest cached ancestor (up to MAX_ANCESTOR_LEVELS levels up), so
 * charts stay visible past the archive's zoom limit; overzoom is an
 * upscaled approximation, never new detail.
 *
 * Since E65 missing tiles stop re-requesting every frame: a fetch
 * that returns no tile (a hole in the archive), fails to decode, or
 * throws is remembered per key and retried at most once every 15 s
 * per visible hole instead of once per draw frame (see
 * TileHoleThrottle); the throttle is cleared whenever the source set
 * changes, because a replaced archive may fill old holes.
 *
 * Honest limitations, deliberate: viewport
 * selection is per tile (metadata bounds are not consulted, archives
 * simply render their holes), and ancestors deeper than
 * MAX_ANCESTOR_LEVELS - or whose quadrant falls below one source
 * pixel - are not drawn. KAP charts render through the sibling
 * LocalKapLayer since E25/U103 (this KDoc previously and wrongly said
 * they remained listed-but-not-rendered; corrected in E59).
 *
 * Registered by SailingMapLayerController at Z 1.10f behind
 * NAUTICAL_SHOW_RASTER_CHARTS, the same toggle the raster settings
 * control sheet drives.
 */
class LocalMbtilesLayer(private val mapActivity: MapActivity) : OsmandMapLayer(mapActivity) {

    private val app = mapActivity.app
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val tileCache = TileBitmapCache(TileBitmapCache.defaultBudgetBytes())
    private val inFlightRequests = mutableSetOf<String>()

    // E65: per-tile negative-result throttle; see TileHoleThrottle.
    private val holeThrottle = TileHoleThrottle()

    // Chart file name -> tile source; rebuilt by updateSources() after
    // every import or delete, and once lazily on the first draw so
    // charts imported before this layer existed still render. Sources
    // no longer in the map are closed so their SQLite handles die with
    // the chart, matched by map key (metadata.name may differ from the
    // file name).
    @Volatile private var sources: Map<String, MBTilesTileSource> = emptyMap()
    @Volatile private var sourcesSignature: String? = null
    @Volatile private var sourcesResolved = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        alpha = 255
    }

    private val drawRect = RectF()
    private val parentSrcRect = Rect()
    private var lastNightVision = false

    override fun destroyLayer() {
        scope.cancel()
        tileCache.evictAll()
        holeThrottle.clear()
        sources.values.forEach { it.close() }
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

        val zoom = tileBox.zoom
        val bounds = tileBox.tileBounds ?: return

        val left = floor(bounds.left).toInt()
        val top = floor(bounds.top).toInt()
        val right = ceil(bounds.right).toInt()
        val bottom = ceil(bounds.bottom).toInt()

        // Rotate the canvas by the map's rotation so the archive rotates
        // with the map; drawTile computes its rects through the NoRot
        // accessors (E59). At rotate == 0 this is a no-op and the drawing
        // is identical to the pre-E59 behavior.
        val rotate = tileBox.rotate
        if (rotate != 0f) {
            canvas.save()
            canvas.rotate(rotate, tileBox.centerPixelX.toFloat(), tileBox.centerPixelY.toFloat())
        }
        for (x in left..right) {
            for (y in top..bottom) {
                for ((name, source) in sources) {
                    drawTile(canvas, tileBox, name, source, x, y, zoom)
                }
            }
        }
        if (rotate != 0f) {
            canvas.restore()
        }
    }

    /**
     * Rebuilds the source set from the imported-chart directory.
     * Called by MarineRasterManagerFragment after every import and
     * delete; the tile cache is evicted whenever the set changes so a
     * deleted or replaced chart stops rendering instead of showing
     * stale tiles. The name+mtime+length signature also catches a
     * delete-then-reimport under the same file name. Unreadable
     * archives (getMetadata fails) are skipped honestly.
     */
    fun updateSources() {
        val importer = MarineRasterImporter(app)
        val files = importer.getImportedCharts().filter {
            it.extension.equals("mbtiles", ignoreCase = true)
        }
        val signature = files.joinToString("|") {
            it.name + ":" + it.lastModified() + ":" + it.length()
        }
        if (signature == sourcesSignature) return
        sourcesSignature = signature
        synchronized(inFlightRequests) {
            tileCache.evictAll()
        }
        // A replaced or re-imported archive may fill old holes (E65).
        holeThrottle.clear()
        val newSources = mutableMapOf<String, MBTilesTileSource>()
        val helper = MBTilesHelper(app)
        for (file in files) {
            val metadata = helper.getMetadata(file) ?: continue
            newSources[file.name] = MBTilesTileSource(app, file, metadata)
        }
        val old = sources
        sources = newSources
        // Close SQLite connections of charts that are gone or replaced.
        for ((name, source) in old) {
            if (newSources[name] !== source) source.close()
        }
        mapActivity.mapView.refreshMap()
    }

    private fun drawTile(
        canvas: Canvas,
        tileBox: RotatedTileBox,
        name: String,
        source: MBTilesTileSource,
        x: Int,
        y: Int,
        zoom: Int
    ) {
        // Zoom gating against the archive's min/maxzoom: below the
        // archive there is nothing to draw (no fetch, no render).
        if (zoom < source.minimumZoomSupported) return

        val key = "mbtiles/$name/$zoom/$x/$y"
        val bitmap = tileCache[key]

        // Unrotated map pixels: onDraw has pre-rotated the canvas by
        // tileBox.rotate (E59), so the tile rect must come from the
        // NoRot accessors; zoom equals the box zoom here, which makes
        // these the exact no-rotation counterparts of the previous
        // getPixXFromTile(x, y, zoom) corner queries.
        drawRect.set(
            tileBox.getPixXFromTileXNoRot(x.toDouble()).toFloat(),
            tileBox.getPixYFromTileYNoRot(y.toDouble()).toFloat(),
            tileBox.getPixXFromTileXNoRot((x + 1).toDouble()).toFloat(),
            tileBox.getPixYFromTileYNoRot((y + 1).toDouble()).toFloat()
        )

        if (bitmap != null) {
            canvas.drawBitmap(bitmap, null, drawRect, paint)
            return
        }

        if (zoom <= source.maximumZoomSupported) {
            fetchTile(name, source, zoom, x, y)
        } else {
            // Synthesized overzoom (E60): zoomed above the archive's
            // maxZoom, so fetch the deepest tile covering this position
            // instead (guarded by the same cache/in-flight checks inside
            // fetchTile, so one ancestor fetch serves every tile that
            // maps onto it); the quadrant chain below renders it.
            val oz = zoom - source.maximumZoomSupported
            fetchTile(name, source, source.maximumZoomSupported, x shr oz, y shr oz)
        }

        // Nearest-cached-ancestor quadrant (E60): k == 1 keeps the
        // zoom-flicker fallback of the previous implementation, k > 1
        // renders synthesized overzoom once the ancestor fetch lands.
        // Quadrants that fall below one source pixel are not drawn.
        var k = 1
        while (zoom - k >= 0 && k <= MAX_ANCESTOR_LEVELS) {
            val az = zoom - k
            val ax = x shr k
            val ay = y shr k
            val parentBitmap = tileCache["mbtiles/$name/$az/$ax/$ay"]
            if (parentBitmap != null) {
                val scale = 1 shl k
                val srcW = parentBitmap.width / scale
                val srcH = parentBitmap.height / scale
                if (srcW >= 1 && srcH >= 1) {
                    val srcLeft = (x and (scale - 1)) * srcW
                    val srcTop = (y and (scale - 1)) * srcH
                    parentSrcRect.set(srcLeft, srcTop, srcLeft + srcW, srcTop + srcH)
                    canvas.drawBitmap(parentBitmap, parentSrcRect, drawRect, paint)
                }
                return
            }
            k++
        }
    }

    private fun fetchTile(name: String, source: MBTilesTileSource, zoom: Int, x: Int, y: Int) {
        val key = "mbtiles/$name/$zoom/$x/$y"
        synchronized(inFlightRequests) {
            if (tileCache[key] != null || inFlightRequests.contains(key)) return
            // E65: a recently failed tile (archive hole, failed
            // decode) is not re-requested every frame.
            if (holeThrottle.isThrottled(key)) return
            inFlightRequests.add(key)
        }

        scope.launch(Dispatchers.IO) {
            try {
                // Synchronous SQLite read (TMS row inversion happens
                // inside getBytes); null = hole in the archive, nothing
                // to render. IO errors (e.g. the file was deleted) are
                // swallowed here; updateSources() rebuilds the set.
                val bytes = source.getBytes(x, y, zoom, null)
                if (bytes == null) {
                    // Hole in the archive: throttle the refetch (E65).
                    holeThrottle.mark(key)
                    return@launch
                }
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bitmap != null) {
                    tileCache.put(key, bitmap)
                    withContext(Dispatchers.Main) {
                        mapActivity.mapView.refreshMap()
                    }
                } else {
                    // Undecodable tile: throttle the refetch (E65).
                    holeThrottle.mark(key)
                }
            } catch (_: Exception) {
                holeThrottle.mark(key)
            } finally {
                synchronized(inFlightRequests) {
                    inFlightRequests.remove(key)
                }
            }
        }
    }

    companion object {
        /**
         * Deepest ancestor the quadrant fallback consults (E60). Eight
         * levels is past the useful-blur horizon for 256px tiles (the
         * quadrant is 1 source pixel there); deeper ancestors are
         * skipped rather than drawn.
         */
        private const val MAX_ANCESTOR_LEVELS = 8
    }
}
