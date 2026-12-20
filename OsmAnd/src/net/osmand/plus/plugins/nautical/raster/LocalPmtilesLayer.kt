package net.osmand.plus.plugins.nautical.raster

import android.graphics.*
import net.osmand.data.RotatedTileBox
import net.osmand.plus.activities.MapActivity
import net.osmand.plus.views.layers.base.OsmandMapLayer
import net.osmand.plus.plugins.nautical.NauticalPlugin
import kotlinx.coroutines.*
import kotlin.math.*

/**
 * Renders PMTiles chart archives imported as local files (EB8-05).
 *
 * Every .pmtiles file the MarineRasterImporter accepts is rendered
 * through its own file-backed PmtilesArchiveReader; no server is
 * involved. The drawing follows the proven SignalKPmtilesLayer
 * pattern: async tile fetch on Dispatchers.IO, decoded-bitmap LruCache,
 * parent-tile fallback between zooms, the shared raster opacity
 * setting, the night-vision filter and, since E59, the blend modes
 * of the raster settings control sheet (multiply, and overlay on
 * API 29+), exactly like the MBTiles and KAP layers.
 *
 * Since E59 map rotation is compensated exactly: when
 * tileBox.rotate != 0 the canvas is rotated around the view center
 * and tile rects are computed through the NoRot pixel accessors, so
 * the archive rotates with the map instead of shearing.
 *
 * Since E60 overzoom is synthesized: above the archive's maxZoom the
 * fetch path retries at the archive's deepest tile covering the tile
 * position, and the draw path renders the matching quadrant of the
 * nearest cached ancestor (up to MAX_ANCESTOR_LEVELS levels up),
 * so charts stay visible past the archive's zoom limit instead of
 * disappearing.
 *
 * Since E65 missing tiles stop re-requesting every frame: a fetch
 * that returns no tile (a hole in the archive), fails to decode, or
 * throws is remembered per key and retried at most once every 15 s
 * per visible hole instead of once per draw frame (see
 * TileHoleThrottle); the throttle is cleared whenever the source set
 * changes, because a replaced archive may fill old holes.
 *
 * Honest limitations, deliberate: viewport
 * selection is per tile through the reader (the PMTiles header has no
 * bounds field, unlike MBTiles metadata), brotli/zstd-compressed
 * archives fail closed exactly like the server-backed reader, and
 * ancestors deeper than MAX_ANCESTOR_LEVELS - or whose quadrant
 * falls below one source pixel - are not drawn; overzoom is an
 * upscaled approximation, never new detail.
 *
 * Registered by SailingMapLayerController behind the same
 * NAUTICAL_SHOW_PMTILES display toggle as the Signal K PMTiles
 * overlay, so one switch governs both PMTiles sources.
 */
class LocalPmtilesLayer(private val mapActivity: MapActivity) : OsmandMapLayer(mapActivity) {

    private val app = mapActivity.app
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val tileCache = TileBitmapCache(TileBitmapCache.defaultBudgetBytes())
    private val inFlightRequests = mutableSetOf<String>()

    // E65: per-tile negative-result throttle; see TileHoleThrottle.
    private val holeThrottle = TileHoleThrottle()

    // Chart file name -> reader; rebuilt by updateSources() after every
    // import or delete, and once lazily on the first draw so charts
    // imported before this layer existed still render.
    @Volatile private var archives: Map<String, PmtilesArchiveReader> = emptyMap()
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
        archives = emptyMap()
        super.destroyLayer()
    }

    override fun drawInScreenPixels(): Boolean = false

    override fun onDraw(canvas: Canvas, tileBox: RotatedTileBox, settings: DrawSettings) {
        if (!sourcesResolved) {
            sourcesResolved = true
            updateSources()
        }
        if (archives.isEmpty()) return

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
                for ((name, reader) in archives) {
                    drawTile(canvas, tileBox, name, reader, x, y, zoom)
                }
            }
        }
        if (rotate != 0f) {
            canvas.restore()
        }
    }

    /**
     * Rebuilds the archive set from the imported-chart directory.
     * Called by MarineRasterManagerFragment after every import and
     * delete; the tile cache is evicted whenever the set changes so a
     * deleted or replaced chart stops rendering instead of showing
     * stale tiles. The name+mtime+length signature also catches a
     * delete-then-reimport under the same file name.
     */
    fun updateSources() {
        val importer = MarineRasterImporter(app)
        val files = importer.getImportedCharts().filter {
            it.extension.equals("pmtiles", ignoreCase = true)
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
        archives = files.associate { it.name to PmtilesArchiveReader(it) }
        mapActivity.mapView.refreshMap()
    }

    private fun drawTile(
        canvas: Canvas,
        tileBox: RotatedTileBox,
        name: String,
        reader: PmtilesArchiveReader,
        x: Int,
        y: Int,
        zoom: Int
    ) {
        val key = "local/$name/$zoom/$x/$y"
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

        // Missing: launch the fetch. At zooms above the archive's
        // maxZoom the IO path retries at the deepest covering tile
        // (see fetchTile); the quadrant chain below renders it.
        fetchTile(name, reader, zoom, x, y)

        // Nearest-cached-ancestor quadrant (E60): k == 1 keeps the
        // zoom-flicker fallback of the previous implementation, k > 1
        // renders synthesized overzoom once the ancestor fetch lands.
        // Quadrants that fall below one source pixel are not drawn.
        var k = 1
        while (zoom - k >= 0 && k <= MAX_ANCESTOR_LEVELS) {
            val az = zoom - k
            val ax = x shr k
            val ay = y shr k
            val parentBitmap = tileCache["local/$name/$az/$ax/$ay"]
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

    private fun fetchTile(name: String, reader: PmtilesArchiveReader, zoom: Int, x: Int, y: Int) {
        val key = "local/$name/$zoom/$x/$y"
        synchronized(inFlightRequests) {
            if (tileCache[key] != null || inFlightRequests.contains(key)) return
            // E65: a recently failed tile (archive hole, failed
            // decode) is not re-requested every frame.
            if (holeThrottle.isThrottled(key)) return
            inFlightRequests.add(key)
        }

        scope.launch(Dispatchers.IO) {
            try {
                // Null means the tile is absent from the archive (a
                // hole), out of the archive's zoom range, or uses an
                // unsupported compression: nothing to render at this
                // zoom. IO errors (e.g. the file was deleted) are
                // swallowed here; updateSources() rebuilds the set.
                val bytes = reader.getTileBytes(zoom, x, y)
                if (bytes != null) {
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
                } else {
                    // Synthesized overzoom (E60): zoomed above the
                    // archive's maxZoom, so fetch the deepest tile
                    // covering this position instead; the draw-path
                    // ancestor chain renders its quadrant next frame.
                    // headerOrNull is cheap here - the header is cached
                    // after the call above - and null only for an
                    // unreadable archive, where nothing can be done.
                    // E65: a tile absent at its own zoom (a hole) or an
                    // unreadable header marks the key so the per-frame
                    // refetch storm is throttled; the overzoom retry
                    // goes through the same throttle under its own key.
                    val h = reader.headerOrNull()
                    if (h == null || zoom <= h.maxZoom) {
                        holeThrottle.mark(key)
                        return@launch
                    }
                    val oz = zoom - h.maxZoom
                    fetchTile(name, reader, h.maxZoom, x shr oz, y shr oz)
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
