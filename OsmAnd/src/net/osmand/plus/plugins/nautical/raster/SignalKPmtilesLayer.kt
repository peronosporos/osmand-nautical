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
 * Since E59 the layer carries the full shared raster paint chain
 * (opacity, the night-vision filter and the blend modes of the raster
 * settings control sheet: multiply, and overlay on API 29+) and map
 * rotation is compensated exactly: when tileBox.rotate != 0 the canvas
 * is rotated around the view center and tile rects are computed
 * through the NoRot pixel accessors, so the chart rotates with the
 * map instead of shearing.
 *
 * Honest limitations that remain: only the first PMTiles chart is
 * rendered (no chart picker yet), and brotli/zstd-compressed archives
 * fail closed (no render) per the reader's documented scope.
 */
class SignalKPmtilesLayer(private val mapActivity: MapActivity) : OsmandMapLayer(mapActivity) {

    private val app = mapActivity.app
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val tileCache = TileBitmapCache(TileBitmapCache.defaultBudgetBytes())
    
    private val inFlightRequests = mutableSetOf<String>()

    // EB8-01: lazily resolved from the chart metadata (first chart with a
    // tilemapUrl); null until the server answers. A failed resolution backs
    // off instead of re-querying the chart list for every missing tile.
    private var archiveReader: PmtilesArchiveReader? = null
    private var archiveResolutionBackoffUntil = 0L
    
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        alpha = 255
    }
    
    private val drawRect = RectF()
    private val parentSrcRect = Rect()
    private var lastNightVision = false

    override fun destroyLayer() {
        scope.cancel()
        tileCache.evictAll()
        archiveReader = null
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
        } else {
            fetchTile(zoom, x, y)
            // Fallback to parent tile (zoom - 1, x / 2, y / 2) to eliminate zoom flicker
            if (zoom > 0) {
                val parentZoom = zoom - 1
                val parentX = x shr 1
                val parentY = y shr 1
                val parentKey = "pmtiles/$parentZoom/$parentX/$parentY"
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
    }

    private fun fetchTile(zoom: Int, x: Int, y: Int) {
        val key = "pmtiles/$zoom/$x/$y"
        synchronized(inFlightRequests) {
            if (tileCache[key] != null || inFlightRequests.contains(key)) return
            inFlightRequests.add(key)
        }
        
        scope.launch(Dispatchers.IO) {
            try {
                val reader = resolveArchiveReader() ?: return@launch
                // Null means the tile is absent from the archive (a hole)
                // or uses an unsupported compression: nothing to render.
                val bytes = reader.getTileBytes(zoom, x, y) ?: return@launch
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

    /**
     * Resolves the PMTiles reader once from the Signal K chart metadata:
     * the tilemapUrl field is the documented client mechanism (EB8-02).
     * Honest failures (no engine, no server, no chart with a tilemapUrl)
     * return null and back off for [ARCHIVE_RESOLUTION_RETRY_MS] so the
     * map does not re-query the chart list for every absent tile.
     */
    private suspend fun resolveArchiveReader(): PmtilesArchiveReader? {
        archiveReader?.let { return it }
        if (System.currentTimeMillis() < archiveResolutionBackoffUntil) return null
        val engine = NauticalPlugin.engine ?: return null
        val rest = engine.getRestService()
        val charts = rest?.getCharts()?.body()?.values
        val chart = charts?.firstOrNull { !it.tilemapUrl.isNullOrBlank() }
        if (chart == null) {
            archiveResolutionBackoffUntil = System.currentTimeMillis() + ARCHIVE_RESOLUTION_RETRY_MS
            return null
        }
        val client = NauticalPlugin.getInstance()?.okHttpClient ?: return null
        val reader = PmtilesArchiveReader(client, chart.tilemapUrl!!)
        archiveReader = reader
        return reader
    }

    companion object {
        private const val ARCHIVE_RESOLUTION_RETRY_MS = 30_000L
    }
}
