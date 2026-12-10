package net.osmand.plus.plugins.nautical.s57

import net.osmand.PlatformUtil
import java.io.File
import java.nio.charset.Charset

/**
 * The exchange set catalogue (CATALOG.031) of an S-57/S-63 ENC exchange
 * set (IHO S-57 Part 3 catalogue file; S-63 1.2.1 relies on it for the
 * data client duties implemented here):
 *
 *  - SSE 16: the CRC of the ENC after decryption and decompression must
 *    validate against the CRCS value the catalogue lists for the file.
 *  - S-63 10.7.1: no base cells or updates are imported when their issue
 *    date (ISDT of the CATD-COMT field) is greater than the expiry date
 *    of the installed cell permit (SSE 15 warning).
 *  - SSE 27: currency, approximated locally by the updates the catalogue
 *    lists for a cell versus the updates actually installed.
 *
 * Record walking uses the same ISO 8211 leader/directory technique as
 * [S57FileReader] (leader: record length [0..5), field-area base
 * address [12..17), field-length size [20], field-position size [21],
 * tag size [23]; the data descriptive record is skipped whole via
 * leader byte 6 == 'L'), verified against the genuine IHO S-64 update
 * cell fixture of S57UpdateFileReaderTest. The CATD subfield layout
 * follows the catalogue field definition every producer writes into
 * the file's DDR (transcribed from GDAL's iso8211 mkcatalog.cpp, which
 * encodes the S-57 Part 3 catalogue definition, and matching Frank
 * Warmerdam's 8211view dump of a genuine catalog):
 *
 *  RCNM A(2) fixed, RCID I(10) fixed, FILE A, LFIL A, VOLM A, IMPL A(3)
 *  fixed, SLAT R, WLON R, NLAT R, ELON R, CRCS A, COMT A,
 *
 * where variable-length subfields are 0x1F unit-separator terminated
 * and the last one (COMT) ends at the 0x1E field terminator. Malformed
 * input never throws: parsing stops at the first record whose leader
 * cannot be decoded and every entry recovered before it is kept. The
 * CRC algorithm is the CRC32 of the S-63 standard (verified against
 * the user permit and cell permit test vectors of S-63 section 10).
 */
class S57Catalog private constructor(val entries: List<Entry>) {

    /**
     * One CATD record. [crcs] is the CRC32 (8 hex characters) of the
     * unencrypted file content, or null when the catalogue lists none
     * (text files and catalogues carry no CRCS). [issueDate] is the
     * ISDT of the CATD-COMT field (yyyyMMdd), or null when absent.
     */
    data class Entry(
        val fileName: String,
        val cellName: String,
        val updateNumber: Int,
        val crcs: String?,
        val issueDate: Long?
    )

    private val byCellAndUpdate: Map<String, Map<Int, Entry>> =
        entries.groupBy { it.cellName }.mapValues { group -> group.value.associateBy { it.updateNumber } }

    /** The catalogue entry of a cell file, or null when the set does not list it. */
    fun entryFor(cellName: String, updateNumber: Int): Entry? =
        byCellAndUpdate[cellName.uppercase()]?.get(updateNumber)

    /**
     * The update numbers (1..999) the catalogue lists for a cell; a base
     * cell entry is not an update and is excluded.
     */
    fun cataloguedUpdates(cellName: String): Set<Int> =
        byCellAndUpdate[cellName.uppercase()]?.keys?.filter { it > 0 }?.toSet() ?: emptySet()

    companion object {
        private val log = PlatformUtil.getLog(S57Catalog::class.java)

        private val ISO_8859_1: Charset = Charset.forName("ISO-8859-1")
        private const val FIELD_TERMINATOR = 0x1E
        private const val UNIT_SEPARATOR = 0x1F

        fun empty(): S57Catalog = S57Catalog(emptyList())

        /**
         * Parses every catalogue file (a set has exactly one CATALOG.031;
         * several are merged harmlessly, later entries win per cell).
         * Read failures are logged and never propagate.
         */
        fun parse(catalogFiles: List<File>): S57Catalog {
            val entries = ArrayList<Entry>()
            for (file in catalogFiles) {
                try {
                    file.inputStream().use { stream ->
                        entries.addAll(parseRecords(stream.readBytes(), file.name))
                    }
                } catch (e: Exception) {
                    log.error("S-57: Failed to read catalogue ${file.name}", e)
                }
            }
            return S57Catalog(entries)
        }

        private fun parseRecords(data: ByteArray, sourceName: String): List<Entry> {
            val entries = ArrayList<Entry>()
            var offset = 0
            while (offset + 24 <= data.size) {
                val recordLength = decodeAsciiInt(data, offset, 5)
                val fieldAreaStart = decodeAsciiInt(data, offset + 12, 5)
                if (recordLength == null || fieldAreaStart == null ||
                        recordLength <= 24 || fieldAreaStart < 25 || fieldAreaStart > recordLength ||
                        offset + recordLength > data.size) {
                    log.warn("S-57: catalogue $sourceName: malformed record leader at offset $offset; ${entries.size} CATD entries recovered")
                    break
                }
                // ISO 8211: leader byte 6 is 'L' for the data descriptive
                // record; its field definitions are not data. See the
                // matching skip in S57FileReader.
                if (data[offset + 6] == 'L'.code.toByte()) {
                    offset += recordLength
                    continue
                }
                val lenFieldLength = data[offset + 20] - '0'.code
                val lenFieldPos = data[offset + 21] - '0'.code
                val lenFieldTag = data[offset + 23] - '0'.code
                if (lenFieldLength <= 0 || lenFieldPos <= 0 || lenFieldTag <= 0) {
                    log.warn("S-57: catalogue $sourceName: malformed directory entry sizes at offset $offset")
                    break
                }
                val entryLength = lenFieldTag + lenFieldLength + lenFieldPos
                var cursor = offset + 24
                var catd: ByteArray? = null
                while (cursor + entryLength <= offset + fieldAreaStart) {
                    val tag = String(data, cursor, lenFieldTag, ISO_8859_1).trim()
                    val length = decodeAsciiInt(data, cursor + lenFieldTag, lenFieldLength) ?: break
                    val pos = decodeAsciiInt(data, cursor + lenFieldTag + lenFieldLength, lenFieldPos) ?: break
                    if (length >= 0 && pos >= 0 && fieldAreaStart + pos + length <= recordLength && tag == "CATD") {
                        val from = offset + fieldAreaStart + pos
                        if (from + length <= offset + recordLength) {
                            catd = data.copyOfRange(from, from + length)
                        }
                    }
                    cursor += entryLength
                }
                if (catd != null) {
                    parseCatd(catd)?.let { entries.add(it) }
                }
                offset += recordLength
            }
            return entries
        }

        /**
         * Decodes the CATD subfields of one record. Records that do not
         * carry the catalog record name (RCNM "CD") are not catalog
         * entries and are ignored.
         */
        private fun parseCatd(field: ByteArray): Entry? {
            val data = if (field.isNotEmpty() && field[field.size - 1] == FIELD_TERMINATOR.toByte()) {
                field.copyOfRange(0, field.size - 1)
            } else {
                field
            }
            var cursor = 0

            // Fixed-format subfields carry no unit separator; variable ones
            // are 0x1F terminated (the last ends with the field area).
            fun fixed(n: Int): String? {
                if (cursor + n > data.size) {
                    return null
                }
                val value = String(data, cursor, n, ISO_8859_1)
                cursor += n
                return value
            }

            fun variable(): String {
                val start = cursor
                while (cursor < data.size && data[cursor] != UNIT_SEPARATOR.toByte()) {
                    cursor++
                }
                val value = String(data, start, cursor - start, ISO_8859_1)
                if (cursor < data.size) {
                    cursor++
                }
                return value
            }

            val rcnm = fixed(2)?.trim() ?: return null
            if (rcnm != "CD") {
                return null
            }
            if (fixed(10) == null) {
                return null // RCID I(10)
            }
            val fileName = variable().trim()
            variable() // LFIL
            variable() // VOLM
            fixed(3) ?: return null // IMPL A(3): BIN data sets, ASC text files
            variable() // SLAT
            variable() // WLON
            variable() // NLAT
            variable() // ELON
            val crcs = variable().trim().uppercase()
            val comt = variable()

            val validCrcs = if (crcs.length == 8 && crcs.all { it.isDigit() || it in 'A'..'F' }) crcs else null
            return Entry(
                fileName = fileName,
                cellName = S57CellFiles.cellName(fileName),
                updateNumber = S57CellFiles.updateNumber(fileName),
                crcs = validCrcs,
                issueDate = parseIssueDate(comt)
            )
        }

        /**
         * The CATD-COMT of an S-63 exchange set carries four or five comma
         * separated KEY=VALUE subfields, the final one punctuated by a
         * semicolon (S-63 1.2.1 data management), for example
         * "VERSION=1.0,EDTN=1,UPDN=0,UADT=20060703,ISDT=20060703;".
         * UADT is prohibited for update files, so entries of update cells
         * carry four subfields.
         */
        private fun parseIssueDate(comt: String): Long? {
            val body = comt.trim().trimEnd(';')
            for (part in body.split(',')) {
                val pair = part.split('=', limit = 2)
                if (pair.size == 2 && pair[0].trim().uppercase() == "ISDT") {
                    return pair[1].trim().toLongOrNull()
                }
            }
            return null
        }

        private fun decodeAsciiInt(bytes: ByteArray, from: Int, length: Int): Int? {
            var value = 0
            var seen = false
            for (i in from until from + length) {
                val b = bytes[i]
                if (b == ' '.code.toByte()) continue
                if (b < '0'.code.toByte() || b > '9'.code.toByte()) return null
                value = value * 10 + (b - '0'.code)
                seen = true
            }
            return if (seen) value else null
        }
    }
}
