package net.osmand.plus.plugins.nautical.raster

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

/**
 * Minimal PMTiles v3 single-archive reader (EB8-01).
 *
 * Implements the subset of the PMTiles v3 specification
 * (protomaps/PMTiles spec/v3) that this plugin needs:
 * - the fixed 127-byte little-endian header (magic, version, section
 *   offsets/lengths, compression enums, zoom bounds);
 * - directories: column-encoded varints (delta TileIDs, RunLengths,
 *   Lengths, then Offsets where 0 means "contiguous with the previous
 *   entry" and otherwise the value is offset + 1);
 * - one level of leaf directories (the spec allows at most one, so the
 *   reader is complete, not partial);
 * - HTTP range requests for header, directories and tile bytes, or a
 *   file-backed mode for locally imported archives (EB8-05): the same
 *   range windows are served from a RandomAccessFile instead of the
 *   network, and headerOrNull() gives importers a fail-closed
 *   validation entry point.
 *
 * Honest limitations, deliberate: internal compression supports only
 * None and gzip; brotli/zstd archives (spec enum values 3/4) fail closed
 * with a null result rather than a wrong render. If the server ignores
 * the Range header and answers 200 with the whole archive, the reader
 * slices the requested window out of the response, which is correct but
 * memory-heavy; that is acceptable on the LAN-server use case this
 * layer targets.
 *
 * Untested by CI (the plugin-only rule keeps test files out of scope):
 * the spec examples pinned during development are z1 (0,0)=1, (0,1)=2,
 * (1,1)=3, (1,0)=4, z2 (0,0)=5 and z12/3423/1763=19078479, all verified
 * against this Hilbert implementation.
 */
class PmtilesArchiveReader private constructor(
    private val client: OkHttpClient?,
    private val archiveUrl: String?,
    private val localFile: File?
) {

    /** Server-backed archive (EB8-01, the Signal K chart overlay path). */
    constructor(client: OkHttpClient, archiveUrl: String) : this(client, archiveUrl, null)

    /** File-backed archive (EB8-05, locally imported PMTiles charts). */
    constructor(localFile: File) : this(null, null, localFile)

    private val description: String
        get() = localFile?.absolutePath ?: archiveUrl ?: "unknown archive"

    data class Header(
        val rootDirectoryOffset: Long,
        val rootDirectoryLength: Long,
        val leafDirectoriesOffset: Long,
        val tileDataOffset: Long,
        val internalCompression: Int,
        val tileType: Int,
        val minZoom: Int,
        val maxZoom: Int
    )

    internal class Entry(
        val tileId: Long,
        val runLength: Long,
        val length: Long,
        val offset: Long
    )

    @Volatile private var header: Header? = null
    @Volatile private var rootDirectory: List<Entry>? = null
    private val leafDirectories = ConcurrentHashMap<Long, List<Entry>>()

    /**
     * Returns the (compressed) tile bytes for z/x/y, or null when the tile
     * is absent from the archive (a hole), outside the archive's zoom
     * range, or when the archive uses an unsupported compression. Throws
     * on network/protocol errors so callers can distinguish IO failure
     * from a legitimately missing tile.
     */
    suspend fun getTileBytes(z: Int, x: Int, y: Int): ByteArray? = withContext(Dispatchers.IO) {
        val h = header ?: readHeader().also { header = it }
        if (z < h.minZoom || z > h.maxZoom) return@withContext null
        val tileId = tileIdFromZxy(z, x, y)
        if (tileId < 0) return@withContext null

        var entry = findEntry(rootDirectory ?: readRootDirectory(h).also { rootDirectory = it }, tileId)
            ?: return@withContext null
        if (entry.runLength == 0L) {
            // Leaf directory pointer: offset is relative to the leaf
            // directories section (spec section 4.1).
            val leaf = leafDirectories[entry.offset] ?: run {
                val bytes = fetchRange(h.leafDirectoriesOffset + entry.offset, entry.length)
                    ?: return@withContext null
                val parsed = parseDirectory(bytes, h.internalCompression)
                    ?: return@withContext null
                leafDirectories[entry.offset] = parsed
                parsed
            }
            entry = findEntry(leaf, tileId) ?: return@withContext null
        }
        if (entry.runLength <= 0L) return@withContext null
        if (tileId < entry.tileId || tileId >= entry.tileId + entry.runLength) return@withContext null
        val tileOffset = h.tileDataOffset + entry.offset + (tileId - entry.tileId) * entry.length
        fetchRange(tileOffset, entry.length)
    }

    private fun readHeader(): Header {
        val bytes = fetchRange(0, HEADER_SIZE.toLong()) ?: throw IOException("PMTiles header fetch failed for $description")
        return parseHeader(bytes) ?: throw IOException("PMTiles header malformed for $description")
    }

    private fun readRootDirectory(h: Header): List<Entry> {
        val bytes = fetchRange(h.rootDirectoryOffset, h.rootDirectoryLength)
            ?: throw IOException("PMTiles root directory fetch failed for $description")
        return parseDirectory(bytes, h.internalCompression)
            ?: throw IOException("PMTiles root directory malformed for $description")
    }

    /**
     * Fail-closed validation entry point for importers: returns the
     * parsed header, or null when the file is unreadable, not a PMTiles
     * v3 archive, or uses an unsupported internal compression (brotli or
     * zstd, per the documented scope above).
     */
    fun headerOrNull(): Header? = try {
        header ?: readHeader().also { header = it }
    } catch (_: Exception) {
        null
    }

    /**
     * Fetches [offset, offset + length - 1] from the archive: a
     * RandomAccessFile window for locally imported files, an HTTP byte
     * range otherwise. A 206 answer is used as-is; a 200 answer (server
     * ignoring Range) is sliced if the window fits inside the body.
     */
    private fun fetchRange(offset: Long, length: Long): ByteArray? {
        if (offset < 0 || length <= 0 || length > MAX_RANGE_BYTES) return null
        localFile?.let { file ->
            return try {
                RandomAccessFile(file, "r").use { raf ->
                    if (raf.length() < offset + length) return null
                    raf.seek(offset)
                    val buffer = ByteArray(length.toInt())
                    var read = 0
                    while (read < buffer.size) {
                        val n = raf.read(buffer, read, buffer.size - read)
                        if (n < 0) return null
                        read += n
                    }
                    buffer
                }
            } catch (_: IOException) {
                null
            }
        }
        val httpClient = client ?: return null
        val url = archiveUrl ?: return null
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=$offset-${offset + length - 1}")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body ?: return null
            val bytes = body.bytes()
            return when {
                response.code == 206 -> bytes
                offset == 0L && bytes.size.toLong() >= length -> bytes.copyOf(length.toInt())
                bytes.size.toLong() >= offset + length ->
                    bytes.copyOfRange(offset.toInt(), (offset + length).toInt())
                else -> null
            }
        }
    }

    internal fun parseHeader(bytes: ByteArray): Header? {
        if (bytes.size < HEADER_SIZE) return null
        for (i in MAGIC.indices) {
            if (bytes[i] != MAGIC[i]) return null
        }
        if (bytes[7] != 3.toByte()) return null

        fun u64(off: Int): Long {
            var v = 0L
            for (i in 7 downTo 0) {
                v = (v shl 8) or (bytes[off + i].toLong() and 0xFF)
            }
            return v
        }
        val internalCompression = bytes[97].toInt() and 0xFF
        if (internalCompression != COMPRESSION_UNKNOWN && internalCompression != COMPRESSION_NONE &&
            internalCompression != COMPRESSION_GZIP
        ) return null // brotli/zstd: fail closed instead of wrong render
        return Header(
            rootDirectoryOffset = u64(8),
            rootDirectoryLength = u64(16),
            leafDirectoriesOffset = u64(40),
            tileDataOffset = u64(56),
            internalCompression = internalCompression,
            tileType = bytes[99].toInt() and 0xFF,
            minZoom = bytes[100].toInt() and 0xFF,
            maxZoom = bytes[101].toInt() and 0xFF
        )
    }

    /**
     * Parses a serialized directory per spec section 4.2: decompress by
     * internal compression, read varint entry count, then the four
     * columns (delta TileIDs, RunLengths, Lengths, Offsets).
     */
    internal fun parseDirectory(raw: ByteArray, internalCompression: Int): List<Entry>? {
        val bytes = when (internalCompression) {
            COMPRESSION_UNKNOWN, COMPRESSION_NONE -> raw
            COMPRESSION_GZIP -> GZIPInputStream(ByteArrayInputStream(raw)).use { it.readBytes() }
            else -> return null
        }
        val cursor = VarintCursor(bytes)
        val n = cursor.uvarint()
        if (n <= 0 || n > MAX_DIRECTORY_ENTRIES) return null
        val count = n.toInt()

        val tileIds = LongArray(count)
        var lastId = 0L
        for (i in 0 until count) {
            lastId += cursor.uvarint()
            tileIds[i] = lastId
        }
        val runLengths = LongArray(count)
        for (i in 0 until count) runLengths[i] = cursor.uvarint()
        val lengths = LongArray(count)
        for (i in 0 until count) lengths[i] = cursor.uvarint()
        val offsets = LongArray(count)
        var previousEnd = 0L // previous entry's offset + length; 0 before the first entry
        for (i in 0 until count) {
            val v = cursor.uvarint()
            offsets[i] = if (v == 0L) previousEnd else v - 1
            previousEnd = offsets[i] + lengths[i]
        }
        return (0 until count).map { Entry(tileIds[it], runLengths[it], lengths[it], offsets[it]) }
    }

    /**
     * Binary search per the reference algorithm: an exact TileID match
     * wins; otherwise the last entry with TileID < target either covers
     * the target through its run length or (runLength 0) points at the
     * leaf directory that may contain it.
     */
    internal fun findEntry(entries: List<Entry>, tileId: Long): Entry? {
        var lo = 0
        var hi = entries.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val e = entries[mid]
            when {
                tileId > e.tileId -> lo = mid + 1
                tileId < e.tileId -> hi = mid - 1
                else -> return e
            }
        }
        if (hi >= 0) {
            val e = entries[hi]
            if (e.runLength > 0 && tileId >= e.tileId && tileId < e.tileId + e.runLength) return e
            if (e.runLength == 0L && tileId > e.tileId) return e
        }
        return null
    }

    private class VarintCursor(val bytes: ByteArray) {
        var pos = 0

        fun uvarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                if (pos >= bytes.size) throw EOFException("PMTiles varint truncated")
                val b = bytes[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
                if (shift > 63) throw EOFException("PMTiles varint longer than 64 bits")
            }
        }
    }

    companion object {
        internal const val HEADER_SIZE = 127
        private val MAGIC = "PMTiles".toByteArray(Charsets.US_ASCII)

        internal const val COMPRESSION_UNKNOWN = 0
        internal const val COMPRESSION_NONE = 1
        internal const val COMPRESSION_GZIP = 2

        /** Sanity bound against corrupted length fields (directory entries / range size). */
        internal const val MAX_DIRECTORY_ENTRIES = 1_000_000L
        internal const val MAX_RANGE_BYTES = 64L * 1024 * 1024

        /**
         * Zoom-level z starts at TileID (4^z - 1) / 3; within the level,
         * TileIDs follow the Hilbert curve distance of (x, y) on a
         * 2^z x 2^z grid. Verified against the spec's table (z1: 1..4,
         * z2 (0,0): 5) and example (z12/3423/1763: 19078479).
         * Returns -1 for out-of-range coordinates.
         */
        internal fun tileIdFromZxy(z: Int, x: Int, y: Int): Long {
            if (z < 0 || z > 26) return -1
            val n = 1 shl z
            if (x < 0 || y < 0 || x >= n || y >= n) return -1
            val start = ((1L shl (2 * z)) - 1) / 3
            var d = 0L
            var tx = x
            var ty = y
            var s = n ushr 1
            while (s > 0) {
                val rx = if ((tx and s) != 0) 1 else 0
                val ry = if ((ty and s) != 0) 1 else 0
                d += s.toLong() * s.toLong() * ((3 * rx) xor ry)
                if (ry == 0) {
                    if (rx == 1) {
                        tx = s - 1 - tx
                        ty = s - 1 - ty
                    }
                    val t = tx
                    tx = ty
                    ty = t
                }
                s = s shr 1
            }
            return start + d
        }
    }
}
