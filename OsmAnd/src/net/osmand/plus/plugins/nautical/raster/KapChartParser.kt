package net.osmand.plus.plugins.nautical.raster

import net.osmand.PlatformUtil
import net.osmand.data.QuadRect
import java.io.File
import java.io.FileInputStream
import java.nio.charset.Charset

class KapChartParser {
    private val log = PlatformUtil.getLog(KapChartParser::class.java)

    // REF/n,pixel,line,lat,lon (pixel = x, line = y, per GDAL's BSB GCP scan).
    data class KapRefPoint(val x: Double, val y: Double, val lat: Double, val lon: Double)

    data class KapMetadata(
        val name: String,
        val scale: Int,
        val projection: String,
        val datum: String,
        val bounds: QuadRect?,
        val soundingsDatum: String,
        val refPoints: List<KapRefPoint> = emptyList()
    )

    fun parseHeader(file: File): KapMetadata? {
        return try {
            FileInputStream(file).use { input ->
                val reader = input.bufferedReader(Charset.forName("ISO-8859-1"))
                var line: String?
                var name = file.nameWithoutExtension
                var scale = 0
                var projection = "Unknown"
                var datum = "Unknown"
                var soundingsDatum = "Unknown"
                val refPoints = mutableListOf<KapRefPoint>()
                val plyPoints = mutableListOf<RefPoint>()

                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: break
                    if (l.isEmpty()) continue
                    
                    // Header ends at NULL or specific line
                    if (l.contains('\u001A')) break 

                    val parts = l.split("/")
                    if (parts.size < 2) continue
                    
                    val tag = parts[0]
                    val fields = parts[1].split(",").associate {
                        val sub = it.split("=")
                        if (sub.size == 2) sub[0] to sub[1] else it to ""
                    }

                    when (tag) {
                        "BSB" -> {
                            name = fields["NA"] ?: name
                        }
                        "KNP" -> {
                            scale = fields["SC"]?.toIntOrNull() ?: scale
                            projection = fields["PR"] ?: projection
                            soundingsDatum = fields["SD"] ?: soundingsDatum
                            // GD is the geodetic datum of the chart (e.g.
                            // WGS84, NAD83) per the BSB header record set.
                            fields["GD"]?.takeIf { it.isNotBlank() }?.let { datum = it }
                        }
                        "REF" -> {
                            // format: REF/id,pixel,line,lat,lon
                            val refParts = parts[1].split(",")
                            if (refParts.size >= 5) {
                                val x = refParts[1].toDoubleOrNull()
                                val y = refParts[2].toDoubleOrNull()
                                val lat = refParts[3].toDoubleOrNull()
                                val lon = refParts[4].toDoubleOrNull()
                                if (x != null && y != null && lat != null && lon != null) {
                                    refPoints.add(KapRefPoint(x, y, lat, lon))
                                }
                            }
                        }
                        "PLY" -> {
                            // PLY/n,lat,lon: the chart border polygon, i.e.
                            // the true coverage. REF points are calibration
                            // points and need not sit at the chart corners.
                            val plyParts = parts[1].split(",")
                            if (plyParts.size >= 3) {
                                val lat = plyParts[1].toDoubleOrNull()
                                val lon = plyParts[2].toDoubleOrNull()
                                if (lat != null && lon != null) {
                                    plyPoints.add(RefPoint(lat, lon))
                                }
                            }
                        }
                    }
                }

                val bounds = if (plyPoints.isNotEmpty()) {
                    envelopeOf(plyPoints)
                } else if (refPoints.isNotEmpty()) {
                    // REF points are KapRefPoint now; the envelope only needs lat/lon.
                    envelopeOf(refPoints.map { RefPoint(it.lat, it.lon) })
                } else null

                KapMetadata(name, scale, projection, datum, bounds, soundingsDatum, refPoints)
            }
        } catch (e: Exception) {
            log.error("Failed to parse KAP header: ${e.message}")
            null
        }
    }

    private data class RefPoint(val lat: Double, val lon: Double)

    private fun envelopeOf(points: List<RefPoint>): QuadRect {
        var minLat = 90.0
        var maxLat = -90.0
        var minLon = 180.0
        var maxLon = -180.0
        for (p in points) {
            minLat = kotlin.math.min(minLat, p.lat)
            maxLat = kotlin.math.max(maxLat, p.lat)
            minLon = kotlin.math.min(minLon, p.lon)
            maxLon = kotlin.math.max(maxLon, p.lon)
        }
        return QuadRect(minLon, maxLat, maxLon, minLat)
    }
}
