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
 * the archive's min/maxzoom so tiles outside the range never launch
 * per-frame SQLite queries; cached parent quadrants still cover
 * overzoom above maxZoom.
 *
 * Since E59 map rotation is compensated exactly: when
 * tileBox.rotate != 0 the canvas is rotated around the view center
 * and tile rects are computed through the NoRot pixel accessors, so
 * the archive rotates with the map instead of shearing.
 *
 * Honest limitations, deliberate: no synthesized overzoom above the
 * archive's maxZoom (only cached parent quadrants), viewport
 * selection is per tile (metadata bounds are not consulted, archives
 * simply render their holes). KAP charts render through the sibling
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
        // archive there is nothing to draw; above maxZoom only cached
        // parent quadrants are drawn and no fetch is launched, so
        // out-of-range tiles never re-query SQLite every frame.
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
        }

        // Fallback to parent tile (zoom - 1, x / 2, y / 2) to
        // eliminate zoom flicker, like the sibling PMTiles layers.
        if (zoom > 0) {
            val parentZoom = zoom - 1
            val parentX = x shr 1
            val parentY = y shr 1
            val parentKey = "mbtiles/$name/$parentZoom/$parentX/$parentY"
            val parentBitmap = tileCache[parentKey]
            if (parentBitmap != null) {
                val halfW = parentBitmap.width / 2
                val halfH = parentBitmap.height / 2
                val srcLeft = if ((x and 1) != 0) halfW else 0
                val srcTop = if ((y and 1) != 0) halfH else 0
                parentSrcRect.set(srcLeft, srcTop, srcLeft + halfW, srcTop + halfH)
                canvas.drawBitmap(parentBitmap, parentSrcRect, drawRect, paint)
            }
        }
    }

    private fun fetchTile(name: String, source: MBTilesTileSource, zoom: Int, x: Int, y: Int) {
        val key = "mbtiles/$name/$zoom/$x/$y"
        synchronized(inFlightRequests) {
            if (tileCache[key] != null || inFlightRequests.contains(key)) return
            inFlightRequests.add(key)
        }

        scope.launch(Dispatchers.IO) {
            try {
                // Synchronous SQLite read (TMS row inversion happens
                // inside getBytes); null = hole in the archive, nothing
                // to render. IO errors (e.g. the file was deleted) are
                // swallowed here; updateSources() rebuilds the set.
                val bytes = source.getBytes(x, y, zoom, null) ?: return@launch
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bitmap != null) {
                    tileCache.put(key, bitmap)
                    withContext(Dispatchers.Main) {
                        mapActivity.mapView.refreshMap()
                    }
                }
            } catch (_: Exception) {
            } finally {
                synchronized(inFlightRequests) {
                    inFlightRequests.remove(key)
                }
            }
        }
    }
}
