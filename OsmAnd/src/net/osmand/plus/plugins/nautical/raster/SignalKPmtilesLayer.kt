package net.osmand.plus.plugins.nautical.raster

import android.graphics.*
import net.osmand.data.RotatedTileBox
import net.osmand.plus.activities.MapActivity
import net.osmand.plus.views.layers.base.OsmandMapLayer
import net.osmand.plus.plugins.nautical.NauticalPlugin
import kotlinx.coroutines.*
import kotlin.math.*

/**
 * Renders Signal K PMTiles chart overlays.
 *
 * EB8-01 RESOLVED: tiles are now fetched through PmtilesArchiveReader, a
 * PMTiles v3 range-request client, from the archive URL read out of the
 * chart metadata (tilemapUrl of the first chart that publishes one; the
 * metadata-driven URL is the documented client mechanism, EB8-02). The
 * previous implementation assumed a plain z/x/y route that no real
 * signalk-pmtiles-plugin exposes.
 *
 * Since E61 the layer honors the user's chart selection from the raster
 * settings sheet (persisted through the custom-render-property channel
 * in SK_PMTILES_CHART_PROP, "" = the automatic first-chart fallback of
 * the pre-E61 behavior): the reader re-resolves when the selection
 * changes and the tile cache is evicted so the new chart re-fetches; a
 * selected chart that has vanished from the server falls back to the
 * first available chart rather than rendering nothing.
 *
 * Since E59 the layer carries the full shared raster paint chain
 * (opacity, the night-vision filter and the blend modes of the raster
 * settings control sheet: multiply, and overlay on API 29+) and map
 * rotation is compensated exactly: when tileBox.rotate != 0 the canvas
 * is rotated around the view center and tile rects are computed
 * through the NoRot pixel accessors, so the chart rotates with the
 * map instead of shearing.
 *
 * Since E60 overzoom is synthesized: above the archive's maxZoom the
 * fetch path retries at the archive's deepest tile covering the tile
 * position, and the draw path renders the matching quadrant of the
 * nearest cached ancestor (up to MAX_ANCESTOR_LEVELS levels up), so
 * the chart stays visible past the archive's zoom limit; overzoom is
 * an upscaled approximation, never new detail.
 *
 * Since E65 missing tiles stop re-requesting every frame: a fetch
 * that returns no tile (a hole in the archive), fails to decode, or
 * throws is remembered per key and retried at most once every 15 s
 * per visible hole instead of one range request per hole per frame
 * (see TileHoleThrottle); the throttle is cleared on chart-selection
 * changes, because the newly selected chart may fill old holes.
 *
 * Honest limitations that remain: brotli/zstd-compressed archives
 * fail closed (no render) per the reader's documented scope, and
 * ancestors deeper than MAX_ANCESTOR_LEVELS - or whose quadrant
 * falls below one source pixel - are not drawn.
 */
class SignalKPmtilesLayer(private val mapActivity: MapActivity) : OsmandMapLayer(mapActivity) {

    private val app = mapActivity.app
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val tileCache = TileBitmapCache(TileBitmapCache.defaultBudgetBytes())
    
    private val inFlightRequests = mutableSetOf<String>()

    // E65: per-tile negative-result throttle; see TileHoleThrottle.
    private val holeThrottle = TileHoleThrottle()

    // EB8-01: lazily resolved from the chart metadata; null until the
    // server answers. A failed resolution backs off instead of
    // re-querying the chart list for every missing tile.
    private var archiveReader: PmtilesArchiveReader? = null
    private var archiveResolutionBackoffUntil = 0L

    // E61: the persisted selection the cached reader was built for; when
    // the user picks a different chart, the reader and its tiles are
    // dropped so the new archive resolves on the next fetch.
    private var readerBuiltForSelection: String? = null
    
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
        archiveReader = null
        readerBuiltForSelection = null
        super.destroyLayer()
    }

    override fun drawInScreenPixels(): Boolean = false

    override fun onDraw(canvas: Canvas, tileBox: RotatedTileBox, settings: DrawSettings) {
        val plugin = NauticalPlugin.getInstance() ?: return
        val caps = plugin.capabilityManager?.capabilities?.value ?: return
        
        // Check if PMTiles capability is enabled or if generic charts are allowed
        if (!caps.hasCharts) return
        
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

        // Rotate the canvas by the map's rotation so the chart rotates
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
                drawTile(canvas, tileBox, x, y, zoom)
            }
        }
        if (rotate != 0f) {
            canvas.restore()
        }
    }

    private fun drawTile(canvas: Canvas, tileBox: RotatedTileBox, x: Int, y: Int, zoom: Int) {
        val key = "pmtiles/$zoom/$x/$y"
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
        fetchTile(zoom, x, y)

        // Nearest-cached-ancestor quadrant (E60): k == 1 keeps the
        // zoom-flicker fallback of the previous implementation, k > 1
        // renders synthesized overzoom once the ancestor fetch lands.
        // Quadrants that fall below one source pixel are not drawn.
        var k = 1
        while (zoom - k >= 0 && k <= MAX_ANCESTOR_LEVELS) {
            val az = zoom - k
            val ax = x shr k
            val ay = y shr k
            val parentBitmap = tileCache["pmtiles/$az/$ax/$ay"]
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

    private fun fetchTile(zoom: Int, x: Int, y: Int) {
        val key = "pmtiles/$zoom/$x/$y"
        synchronized(inFlightRequests) {
            if (tileCache[key] != null || inFlightRequests.contains(key)) return
            // E65: a recently failed tile (archive hole, failed
            // decode) is not re-requested every frame; this is what
            // keeps a holed server archive from firing a range
            // request per hole per frame.
            if (holeThrottle.isThrottled(key)) return
            inFlightRequests.add(key)
        }
        
        scope.launch(Dispatchers.IO) {
            try {
                val reader = resolveArchiveReader() ?: return@launch
                // Null means the tile is absent from the archive (a
                // hole), out of the archive's zoom range, or uses an
                // unsupported compression: nothing to render at this
                // zoom.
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
                    // range-request storm is throttled; the overzoom
                    // retry goes through the same throttle under its
                    // own key.
                    val h = reader.headerOrNull()
                    if (h == null || zoom <= h.maxZoom) {
                        holeThrottle.mark(key)
                        return@launch
                    }
                    val oz = zoom - h.maxZoom
                    fetchTile(h.maxZoom, x shr oz, y shr oz)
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

    /**
     * Resolves the PMTiles reader from the Signal K chart metadata,
     * honoring the user's persisted chart selection (E61):
     * a non-blank selection picks the chart whose tilemapUrl matches;
     * a blank selection keeps the automatic first-chart rule (the
     * pre-E61 behavior). A selected chart that no longer exists on the
     * server falls back to the first available chart rather than
     * rendering nothing. Honest failures (no engine, no server, no
     * chart with a tilemapUrl) return null and back off for
     * [ARCHIVE_RESOLUTION_RETRY_MS] so the map does not re-query the
     * chart list for every absent tile.
     */
    private suspend fun resolveArchiveReader(): PmtilesArchiveReader? {
        val selection = selectedArchiveUrl()
        archiveReader?.let { reader ->
            if (readerBuiltForSelection == selection) return reader
            // The user picked a different chart (E61): drop the stale
            // reader and its tiles so the new archive resolves and
            // re-fetches cleanly.
            archiveReader = null
            readerBuiltForSelection = null
            tileCache.evictAll()
            // The newly selected chart may fill old holes (E65).
            holeThrottle.clear()
            archiveResolutionBackoffUntil = 0L
        }
        if (System.currentTimeMillis() < archiveResolutionBackoffUntil) return null
        val engine = NauticalPlugin.engine ?: return null
        val rest = engine.getRestService()
        val charts = rest?.getCharts()?.body()?.values
        val chart = if (selection.isBlank()) {
            charts?.firstOrNull { !it.tilemapUrl.isNullOrBlank() }
        } else {
            charts?.firstOrNull { it.tilemapUrl == selection }
                // Honest fallback: the selected chart vanished from the
                // server (renamed or unplugged); the pre-E61 first-chart
                // rule applies rather than rendering nothing.
                ?: charts?.firstOrNull { !it.tilemapUrl.isNullOrBlank() }
        }
        if (chart == null) {
            archiveResolutionBackoffUntil = System.currentTimeMillis() + ARCHIVE_RESOLUTION_RETRY_MS
            return null
        }
        val client = NauticalPlugin.getInstance()?.okHttpClient ?: return null
        val reader = PmtilesArchiveReader(client, chart.tilemapUrl!!)
        archiveReader = reader
        readerBuiltForSelection = selection
        return reader
    }

    /**
     * The persisted chart selection (E61): the chosen chart's tilemapUrl,
     * or "" for the automatic first-chart fallback. Read through the
     * custom-render-property channel (the in-plugin precedent) because
     * every registered preference lives in the read-only OsmandSettings.
     */
    private fun selectedArchiveUrl(): String = try {
        app.settings.getCustomRenderProperty(SK_PMTILES_CHART_PROP, "").get()
    } catch (_: Exception) {
        ""
    }

    companion object {
        private const val ARCHIVE_RESOLUTION_RETRY_MS = 30_000L

        /**
         * E61: custom-prop key for the user-selected Signal K chart's
         * tilemapUrl ("" = automatic first-chart fallback, the pre-E61
         * behavior). Written by the raster settings control sheet's
         * chart picker; read by [selectedArchiveUrl].
         */
        const val SK_PMTILES_CHART_PROP = "nauticalSkPmtilesChartUrl"

        /**
         * Deepest ancestor the quadrant fallback consults (E60). Eight
         * levels is past the useful-blur horizon for 256px tiles (the
         * quadrant is 1 source pixel there); deeper ancestors are
         * skipped rather than drawn.
         */
        private const val MAX_ANCESTOR_LEVELS = 8
    }
}
