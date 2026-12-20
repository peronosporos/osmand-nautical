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
 * Honest limitations, deliberate: no overzoom above the
 * archive's maxZoom (the reader returns null there), viewport
 * selection is per tile through the reader (the PMTiles header has no
 * bounds field, unlike MBTiles metadata), and brotli/zstd-compressed
 * archives fail closed exactly like the server-backed reader.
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
        } else {
            fetchTile(name, reader, zoom, x, y)
            // Fallback to parent tile (zoom - 1, x / 2, y / 2) to
            // eliminate zoom flicker, like the Signal K PMTiles layer.
            if (zoom > 0) {
                val parentZoom = zoom - 1
                val parentX = x shr 1
                val parentY = y shr 1
                val parentKey = "local/$name/$parentZoom/$parentX/$parentY"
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

    private fun fetchTile(name: String, reader: PmtilesArchiveReader, zoom: Int, x: Int, y: Int) {
        val key = "local/$name/$zoom/$x/$y"
        synchronized(inFlightRequests) {
            if (tileCache[key] != null || inFlightRequests.contains(key)) return
            inFlightRequests.add(key)
        }

        scope.launch(Dispatchers.IO) {
            try {
                // Null means the tile is absent from the archive (a
                // hole) or uses an unsupported compression: nothing to
                // render. IO errors (e.g. the file was deleted) are
                // swallowed here; updateSources() rebuilds the set.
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
}
