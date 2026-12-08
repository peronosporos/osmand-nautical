package net.osmand.plus.plugins.nautical.raster

import android.graphics.Bitmap
import net.osmand.PlatformUtil
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Decodes the raster image of BSB/KAP chart files (EB8-04).
 *
 * Faithful port of the reading semantics of GDAL's BSB driver
 * (frmts/bsb/bsb_read.c, MIT licensed): the ASCII header ends at an
 * 0x1A 0x00 marker followed by a color-size byte (1-7 bits); every
 * scanline starts with a big-endian line number accumulated 7 bits
 * per byte whose final byte has the high bit clear; run bytes carry
 * a palette color index in the top colorSize bits and a run length
 * in the remaining low bits, with the 0x80 flag continuing the count
 * by a further 7 bits per extra byte; a zero byte ends a scanline's
 * run sequence (rows may need several sequences to fill); the global
 * RGB/ palette maps color indices to colors. Only the standard .kap
 * variant is supported; NOS/NO1 encrypted files fail closed.
 *
 * Memory: rows are decoded one at a time and sampled directly into a
 * downscaled overview, so no full-size bitmap is ever allocated and
 * even very large NOAA charts (tens of megapixels) decode within a
 * few hundred kilobytes plus the overview itself.
 *
 * Honest limitations, deliberate: sequential decode only (the line
 * offset index table some files carry is not used, it is redundant
 * when reading rows in order); line numbers must match the row index
 * or row index + 1 exactly like GDAL's default; out-of-range palette
 * indices render as palette color 0; a single run longer than the row
 * is clamped to the row end.
 */
class KapImageDecoder(private val file: File) {

    private val log = PlatformUtil.getLog(KapImageDecoder::class.java)

    data class KapOverview(val bitmap: Bitmap, val width: Int, val height: Int)

    /**
     * Decodes the chart into an overview bitmap of at most
     * [maxPixels] pixels (uniform row/column sampling). Returns null
     * (fail closed, with a log line) for anything that is not a
     * decodable standard BSB .kap.
     */
    fun decodeOverview(maxPixels: Int): KapOverview? {
        val reader = KapByteReader(file)
        try {
            if (!reader.looksLikeStandardBsb()) {
                log.error("${file.name}: no BSB/ header (NOS/NO1 files are not supported)")
                return null
            }
            var width = 0
            var height = 0
            val palette = mutableMapOf<Int, Int>()
            // Header lines; the reader consumes 0x1A bytes silently and
            // stops at the NUL that precedes the binary data segment,
            // leaving the 0x1A 0x00 marker unread for findDataStart().
            while (true) {
                val line = reader.readHeaderLine() ?: break
                if (line.length < 4 || line[3] != '/') continue
                if (line.startsWith("BSB/", ignoreCase = true)) {
                    // RA=<width>,<height> per GDAL's token order.
                    val tokens = line.substring(4).split(',')
                    val raIdx = tokens.indexOfFirst { it.startsWith("RA=", ignoreCase = true) }
                    if (raIdx == -1 || raIdx + 1 > tokens.lastIndex) continue
                    width = tokens[raIdx].substring(3).trim().toIntOrNull() ?: width
                    height = tokens[raIdx + 1].trim().toIntOrNull() ?: height
                } else if (line.startsWith("RGB/", ignoreCase = true)) {
                    // RGB/<index>,<r>,<g>,<b>
                    val tokens = line.substring(4).split(',')
                    if (tokens.size >= 4) {
                        val idx = tokens[0].trim().toIntOrNull()
                        val r = tokens[1].trim().toIntOrNull()
                        val g = tokens[2].trim().toIntOrNull()
                        val b = tokens[3].trim().toIntOrNull()
                        if (idx != null && r != null && g != null && b != null && idx in 0..128) {
                            palette[idx] = (0xFF shl 24) or
                                (r.coerceIn(0, 255) shl 16) or
                                (g.coerceIn(0, 255) shl 8) or
                                b.coerceIn(0, 255)
                        }
                    }
                }
            }
            if (width <= 0 || height <= 0 || palette.isEmpty()) {
                log.error("${file.name}: missing RA= size or RGB/ palette")
                return null
            }
            val skipped = reader.findDataStart()
            if (skipped == -1) {
                log.error("${file.name}: 0x1A 0x00 data marker not found")
                return null
            }
            var colorSize = reader.readByte()
            if (colorSize == -1) return null
            // USGS-style files store the color size as an ASCII digit.
            if (skipped > 0 && colorSize in 0x31..0x38) colorSize -= 0x30
            if (colorSize < 1 || colorSize > 7) {
                log.error("${file.name}: bad color size $colorSize")
                return null
            }

            // Dense ARGB palette; undefined indices are opaque black
            // exactly like GDAL's zero-filled color table.
            val pctSize = (palette.keys.max() ?: -1) + 1
            val colors = IntArray(pctSize) { 0xFF000000.toInt() }
            for ((idx, c) in palette) colors[idx] = c

            val valueShift = 7 - colorSize
            val valueMask = ((1 shl colorSize) - 1) shl valueShift
            val countMask = (1 shl (7 - colorSize)) - 1

            // Uniform sampling so the overview never exceeds maxPixels.
            val step = maxOf(1, ceil(sqrt(width.toDouble() * height / maxPixels.toDouble())).toInt())
            val outW = (width + step - 1) / step
            val outH = (height + step - 1) / step
            val out = IntArray(outW * outH)
            val row = IntArray(width)
            var outRow = 0
            try {
                for (y in 0 until height) {
                    reader.decodeRow(row, y, width, valueShift, valueMask, countMask, colors)
                    if (y % step == 0 && outRow < outH) {
                        var ox = 0
                        var x = 0
                        while (x < width && ox < outW) {
                            out[outRow * outW + ox] = row[x]
                            ox++
                            x += step
                        }
                        outRow++
                    }
                }
            } catch (e: IOException) {
                log.error("${file.name}: ${e.message}")
                return null
            }
            if (outRow != outH) {
                log.error("${file.name}: truncated raster ($outRow of $outH rows)")
                return null
            }
            val bitmap = Bitmap.createBitmap(out, outW, outH, Bitmap.Config.ARGB_8888)
            return KapOverview(bitmap, width, height)
        } catch (e: Exception) {
            log.error("KAP decode failed for ${file.name}: ${e.message}")
            return null
        } finally {
            reader.close()
        }
    }

    /**
     * Byte reader over the chart file with GDAL's two-slot pushback
     * (BSBGetc/BSBUngetc), the header-line reader (BSBReadHeaderLine
     * including CR/LF normalization and space-continuation merging)
     * and the raster row decoder (BSBReadScanline).
     */
    private class KapByteReader(file: File) {
        private val raf = RandomAccessFile(file, "r")
        private var saved = -1000
        private var saved2 = -1000
        private val sb = StringBuilder()

        fun readByte(): Int {
            if (saved != -1000) {
                val b = saved
                saved = saved2
                saved2 = -1000
                return b
            }
            return raf.read()
        }

        fun unread(b: Int) {
            if (saved != -1000) saved2 = saved
            saved = b
        }

        /** GDAL scans the first block for "BSB/"; NOS and NO1 files fail closed. */
        fun looksLikeStandardBsb(): Boolean {
            val head = ByteArray(1024)
            val n = raf.read(head)
            raf.seek(0)
            for (i in 0 until maxOf(0, n - 3)) {
                if (head[i] == 'B'.code.toByte() && head[i + 1] == 'S'.code.toByte() &&
                    head[i + 2] == 'B'.code.toByte() && head[i + 3] == '/'.code.toByte()) return true
                if (head[i] == 'N'.code.toByte() && head[i + 1] == 'O'.code.toByte() &&
                    head[i + 2] == 'S'.code.toByte() && head[i + 3] == '/'.code.toByte()) return false
                if (head[i] == 'W'.code.toByte() && head[i + 1] == 'X'.code.toByte() &&
                    head[i + 2] == '\\'.code.toByte() && head[i + 3] == '8'.code.toByte()) return false
            }
            return false
        }

        /**
         * Reads one logical header line. Returns null at EOF or at a
         * NUL byte (the binary section start), pushing the NUL and a
         * preceding 0x1A back so the marker search sees them, exactly
         * like GDAL. Continuation lines (next physical line starts
         * with a space) merge with a comma; 0x1A bytes are consumed.
         */
        fun readHeaderLine(): String? {
            sb.setLength(0)
            var got1A = false
            while (sb.length < 1024) {
                val next = readByte()
                if (next == -1) return null
                if (next == 0) {
                    unread(0)
                    if (got1A) unread(0x1A)
                    return null
                }
                got1A = false
                var ch = next
                if (ch == 0x1A) {
                    got1A = true
                    continue
                }
                if (ch == 10 || ch == 13) {
                    val lf = readByte()
                    if (lf == -1) return null
                    if (lf != 10 && lf != 13) unread(lf)
                    ch = 10
                }
                if (ch == 10) {
                    var test = readByte()
                    if (test == -1) return null
                    if (test != ' '.code) {
                        unread(test)
                        return sb.toString()
                    }
                    while (test == ' '.code) {
                        test = readByte()
                        if (test == -1) return null
                    }
                    unread(test)
                    sb.append(',')
                } else {
                    sb.append(ch.toChar())
                }
            }
            // Pathological overlong line: keep the truncated prefix
            // instead of aborting the whole header (GDAL drops it).
            return sb.toString()
        }

        /**
         * Finds the 0x1A 0x00 data marker (collapsing runs of 0x1A).
         * Returns the skip count (for the ASCII color-size fixup) or
         * -1 when not found within GDAL's 100-byte window.
         */
        fun findDataStart(): Int {
            var skipped = 0
            while (skipped < 100) {
                val first = readByte()
                if (first == -1) return -1
                if (first != 0x1A) {
                    skipped++
                    continue
                }
                val second = readByte()
                if (second == -1) return -1
                if (second == 0x00) return skipped
                if (second == 0x1A) {
                    unread(second)
                    skipped++
                } else {
                    skipped++
                }
            }
            return -1
        }

        /**
         * Decodes row [y] (0-based) into [row]. Mirrors GDAL: leading
         * zero bytes before the line marker are skipped on rows after
         * the first; the marker accumulates 7 bits per byte until a
         * byte with the high bit clear and must equal y or y+1; runs
         * fill the row until a zero byte ends the sequence, repeating
         * until the row is full.
         */
        fun decodeRow(
            row: IntArray,
            y: Int,
            width: Int,
            valueShift: Int,
            valueMask: Int,
            countMask: Int,
            colors: IntArray
        ) {
            var marker = 0
            var b = readByte()
            if (b == -1) throw IOException("EOF in line marker of row $y")
            if (y != 0) {
                while (marker == 0 && b == 0) {
                    b = readByte()
                    if (b == -1) throw IOException("EOF in line marker of row $y")
                }
            }
            while (true) {
                marker = marker * 128 + (b and 0x7F)
                if (b and 0x80 == 0) break
                b = readByte()
                if (b == -1) throw IOException("EOF in line marker of row $y")
            }
            if (marker != y && marker != y + 1) {
                throw IOException("line marker $marker does not match row $y")
            }

            var pix = 0
            do {
                b = readByte()
                if (b == -1) throw IOException("EOF in runs of row $y")
                while (b != 0) {
                    var color = (b and valueMask) shr valueShift
                    if (color >= colors.size) color = 0
                    var count = b and countMask
                    while (b and 0x80 != 0) {
                        b = readByte()
                        if (b == -1) throw IOException("EOF in run count of row $y")
                        count = count * 128 + (b and 0x7F)
                    }
                    if (count > width - pix) count = width - pix
                    val c = colors[color]
                    var i = pix
                    val end = pix + count
                    while (i < end) {
                        row[i] = c
                        i++
                    }
                    pix = end
                    b = readByte()
                    if (b == -1) throw IOException("EOF in runs of row $y")
                }
            } while (pix < width)
        }

        fun close() {
            try {
                raf.close()
            } catch (_: Exception) {
            }
        }
    }
}
