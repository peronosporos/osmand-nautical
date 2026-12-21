package net.osmand.plus.plugins.nautical.s57

import com.vividsolutions.jts.geom.Geometry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import net.osmand.PlatformUtil
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.s63.bridge.S63BridgeStream
import net.osmand.plus.plugins.nautical.s63.ui.S63CredentialStore
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.Collections
import java.util.zip.CRC32

/**
 * High-level spatial index for S-57 features.
 * Delegates directly to persistent SQLite storage to ensure memory efficiency.
 */
class S57SpatialIndex(
    private val app: OsmandApplication,
    private val sqliteHelper: S57SqliteHelper = S57SqliteHelper(app)
) {
    private val log = PlatformUtil.getLog(S57SpatialIndex::class.java)

    private val _indexingStatus = MutableStateFlow(S57IndexStatus(S57IndexStatus.Kind.IDLE))
    val indexingStatus: StateFlow<S57IndexStatus> = _indexingStatus.asStateFlow()

    private val _notUpToDateCells = MutableStateFlow<Set<String>>(emptySet())

    /**
     * Cells whose installed update sequence has a gap (S-63 1.2.1 SSE 23 /
     * SSE 27), or whose exchange set catalogue lists updates that are not
     * installed: a previous update is missing, so the cell is not up to
     * date and a standing warning is required while it is displayed.
     */
    val notUpToDateCells: StateFlow<Set<String>> = _notUpToDateCells.asStateFlow()

    /**
     * Cells already reported to the user during this session, once per
     * cell per SSE code, mirroring the session dedupe of S63BridgeStream.
     * indexCharts may run repeatedly, so without it every catalogue or
     * permit warning would reappear on each re-index.
     */
    companion object {
        private val reportedWarnings = Collections.synchronizedSet(HashSet<String>())
    }

    /**
     * The S-63 credential store, built lazily: plain S-57 cells carry no
     * permits, so the store is only opened when a catalogue entry actually
     * requires a permit expiry comparison (S-63 10.7.1). A construction
     * failure disables ISDT gating for the run instead of failing the
     * whole indexing.
     */
    private var credentialStore: S63CredentialStore? = null
    private var credentialStoreFailed = false

    private fun credentials(): S63CredentialStore? {
        if (credentialStore == null && !credentialStoreFailed) {
            try {
                credentialStore = S63CredentialStore(app)
            } catch (e: Exception) {
                credentialStoreFailed = true
                log.error("S-63: credential store unavailable; ISDT gating disabled (${e.message})")
            }
        }
        return credentialStore
    }

    /** Shows the notice once per session per cell (per SSE code). */
    private fun reportWarning(app: OsmandApplication, dedupeKey: String, message: () -> String) {
        if (reportedWarnings.add(dedupeKey)) {
            app.runInUIThread { app.showToastMessage(message()) }
        }
    }

    /**
     * Counts the CRC-32 of everything read through it, for the SSE 16
     * cross-check against the CRCS value of CATALOG.031. skip() is routed
     * through read() as well: the S-57 parser skips the data descriptive
     * record over this stream, and those bytes belong to the CRC (the
     * S-63 CRC is computed on the unencrypted ENC information as a
     * whole).
     */
    private class Crc32CountingStream(input: InputStream) : FilterInputStream(input) {
        private val crc = CRC32()
        private val delegate: InputStream = input

        override fun read(): Int {
            val value = delegate.read()
            if (value >= 0) {
                crc.update(value)
            }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = delegate.read(buffer, offset, length)
            if (read > 0) {
                crc.update(buffer, offset, read)
            }
            return read
        }

        override fun skip(n: Long): Long {
            val sink = ByteArray(8192)
            var remaining = n
            var skipped = 0L
            while (remaining > 0) {
                val read = delegate.read(sink, 0, minOf(remaining, sink.size.toLong()).toInt())
                if (read < 0) {
                    break
                }
                crc.update(sink, 0, read)
                skipped += read
                remaining -= read
            }
            return skipped
        }

        fun hexValue(): String = java.lang.String.format("%08X", crc.value)
    }
    
    suspend fun indexCharts() = withContext(Dispatchers.IO) {
        val encDir = app.getAppPath("nautical/enc")
        if (!encDir.exists()) {
            encDir.mkdirs()
            _indexingStatus.value = S57IndexStatus(S57IndexStatus.Kind.NO_CHARTS)
            return@withContext
        }

        val files = encDir.listFiles { _, name ->
            S57CellFiles.isChartFile(name)
        } ?: run {
             _indexingStatus.value = S57IndexStatus(S57IndexStatus.Kind.NO_CHARTS)
             return@withContext
        }
        // S-63 signature files (GBI00001.000, S-63 5.3.2) share the cell
        // extension and therefore pass the chart file filter; they are
        // authentication metadata and must not be parsed as charts.
        val chartFiles = files.filterNot { S57CellFiles.isSignatureFileName(it.name) }

        // The exchange set catalogue (CATALOG.031) lists every file of its
        // set with the CRC of the unencrypted file (CRCS) and, for S-63
        // sets, the CATD-COMT issue date (ISDT) of each cell (S-63 1.2.1).
        // It is parsed once here for the S-63 data client duties: the
        // SSE 16 CRC cross-check, the 10.7.1 ISDT import gating and the
        // SSE 27 currency check. The catalogue file itself keeps its
        // standalone chart treatment in the groups below.
        val catalog = try {
            S57Catalog.parse(files.filter { S57CellFiles.isCatalogFile(it.name) })
        } catch (e: Exception) {
            log.error("S-57: catalogue parse failed", e)
            S57Catalog.empty()
        }

        // Group each base cell with its update files (.001... .999) so the
        // update instructions are applied to their own base in numeric
        // order (IHO S-57 Part 3 section 2.6).
        val groups = chartFiles.groupBy { S57CellFiles.cellName(it.name) }
                .map { (cell, groupFiles) -> cell to S57CellFiles.sortGroup(groupFiles) }
                .sortedBy { it.first }

        val notUpToDate = mutableSetOf<String>()
        for ((index, group) in groups.withIndex()) {
            val (cell, groupFiles) = group
            _indexingStatus.value = S57IndexStatus(S57IndexStatus.Kind.CHECKING, index + 1, groups.size, cell)

            // S-63 SSE 23 / SSE 27 currency pre-pass (applies equally to a
            // plain S-57 update sequence, IHO S-57 Part 3 section 2.6): the
            // installed update numbers must be contiguous from 1. A gap
            // means previous update(s) are missing: the update process for
            // the cell is terminated after the sequential prefix and the
            // cell carries a standing not-up-to-date warning.
            val updateNumbers = groupFiles
                .filter { S57CellFiles.isUpdateFile(it.name) }
                .map { S57CellFiles.updateNumber(it.name) }
                .sorted()
            val hasBase = groupFiles.any { S57CellFiles.isBaseFile(it.name) }
            val sequenceGap = hasBase && updateNumbers.isNotEmpty() &&
                    updateNumbers != (1..updateNumbers.last()).toList()
            if (sequenceGap) {
                notUpToDate.add(cell)
                log.warn("S-57: Non sequential update for $cell: installed updates $updateNumbers are missing update(s) before ${updateNumbers.last()} (S-63 SSE 23). The cell is not up to date and must not be used for primary navigation.")
            }

            // S-63 SSE 27 currency, catalogue based: when the base cell of
            // this group belongs to the exchange set described by the
            // installed CATALOG.031, every update the catalogue lists for
            // the cell must also be installed. The gap pre-pass above only
            // sees holes inside the installed sequence; this catches
            // updates that exist in the set but were never copied into
            // the ENC directory, leaving the cell silently out of date.
            // The full SSE 27 comparison against PRODUCTS.TXT (EDTN/
            // UPDN of the SENC) is not possible locally: INFO files are
            // not part of the import chain.
            val cataloguedUpdates = catalog.cataloguedUpdates(cell)
            if (hasBase && catalog.entryFor(cell, 0) != null &&
                    !cataloguedUpdates.all { updateNumbers.contains(it) }) {
                notUpToDate.add(cell)
                log.warn("S-63 SSE 27: catalogue lists update(s) " +
                        cataloguedUpdates.filterNot { updateNumbers.contains(it) } +
                        " of $cell that are not installed; the cell is not up to date and must not be used for primary navigation")
            }

            // A sequence gap also invalidates the persisted rows of the
            // out-of-sequence updates from an earlier sequential install,
            // so the group is re-indexed even when every file looks current.
            if (!sequenceGap && groupFiles.all { sqliteHelper.isFileUpToDate(it.absolutePath, it.lastModified()) }) {
                log.debug("Cell group up-to-date in persistent index: $cell")
                continue
            }
            if (groupFiles.any { S57CellFiles.isUpdateFile(it.name) } &&
                    groupFiles.none { S57CellFiles.isBaseFile(it.name) }) {
                // An update references records of its base cell; applying it
                // without the base would produce a partial, misleading chart.
                log.warn("S-57: Skipping update file(s) of $cell because no base cell (.000/.ENC) is installed")
                continue
            }
            // Clear every row sourced from this cell group so re-indexing
            // starts from a clean state; features dropped by a newer edition
            // or update must not survive in the index.
            for (file in groupFiles) {
                sqliteHelper.removeFile(file.absolutePath)
            }
            // sortGroup orders the base cell first, so when the update
            // files are reached the base has already been opened or failed.
            var baseIndexed = false
            var lastAppliedUpdate = 0
            for (file in groupFiles) {
                val lastModified = file.lastModified()
                _indexingStatus.value = S57IndexStatus(S57IndexStatus.Kind.INDEXING, index + 1, groups.size, file.name)
                if (S57CellFiles.isUpdateFile(file.name) && !baseIndexed) {
                    // The base cell of this group was not indexed (missing
                    // permit, failed authentication or a parse error).
                    // Applying updates without their base would add partial,
                    // misleading content to the index.
                    log.warn("S-57: Skipping update ${file.name} because the base cell of $cell was not indexed")
                    sqliteHelper.removeFile(file.absolutePath)
                    continue
                }
                if (S57CellFiles.isUpdateFile(file.name) &&
                        S57CellFiles.updateNumber(file.name) != lastAppliedUpdate + 1) {
                    // S-63 SSE 23: the update process for a cell must be
                    // terminated when an update is not sequential with the
                    // latest update already applied (or the base itself
                    // failed to open); rows of the skipped update from an
                    // earlier install were already cleared by the group
                    // reset above.
                    log.warn("S-57: Skipping update ${file.name} (S-63 SSE 23): previous update(s) missing; $cell is not up to date and must not be used for primary navigation")
                    sqliteHelper.removeFile(file.absolutePath)
                    continue
                }
                // S-63 10.7.1: no base cells or updates are imported when
                // their issue date (ISDT of the CATD-COMT field of the
                // catalogue entry) is greater than the expiry date of the
                // installed cell permit (SSE 15 warning; the cell may
                // still be imported and displayed for the days covered by
                // the permit).
                val catalogEntry = catalog.entryFor(cell, S57CellFiles.updateNumber(file.name))
                val issueDate = catalogEntry?.issueDate
                if (issueDate != null) {
                    val permitExpiry = credentials()?.getExpiryDate(cell)?.toLongOrNull()
                    if (permitExpiry != null && issueDate > permitExpiry) {
                        log.warn("S-63 10.7.1: ${file.name} issue date $issueDate is later than the expiry date $permitExpiry of the installed $cell permit; not imported (SSE 15)")
                        reportWarning(app, "$cell|SSE15") {
                            // E74 (the E35 deferred residual, the E48 wave's
                            // uncovered pair): the SSE 15 body localizes like
                            // its 25/20/27 siblings; the displayed values are
                            // the same ones the canonical line carried.
                            app.getString(
                                R.string.nautical_s63_error_prefix,
                                app.getString(R.string.nautical_s63_sse15_cell, file.name, issueDate, cell, permitExpiry)
                            )
                        }
                        // The gated file was possibly indexed under an
                        // earlier install; its rows must not survive.
                        sqliteHelper.removeFile(file.absolutePath)
                        continue
                    }
                }
                var opened = false
                try {
                    log.info("Indexing S-63/S-57 chart: ${file.name} (Changed or New)")
                    val stream = S63BridgeStream.open(file, app)
                    if (stream != null) {
                        // S-63 1.2.1 SSE 16: the CRC of the ENC after
                        // decryption and decompression must validate
                        // against the CRCS value the catalogue lists for
                        // the file (the CRC is always computed on the
                        // unencrypted ENC information). The stream is
                        // fully drained after indexing before comparing:
                        // a parse that stopped early on a malformed record
                        // would otherwise compare a partial CRC.
                        val expectedCrc = catalogEntry?.crcs
                        val crcStream = if (expectedCrc != null) Crc32CountingStream(stream) else null
                        val reader = S57FileReader(crcStream ?: stream)
                        sqliteHelper.addFeaturesStreaming(file.absolutePath, lastModified, reader)
                        var crcValidated = true
                        if (crcStream != null) {
                            val sink = ByteArray(8192)
                            while (crcStream.read(sink) >= 0) {
                                // drain the decrypted body so the CRC covers it whole
                            }
                            val actualCrc = crcStream.hexValue()
                            if (actualCrc != expectedCrc) {
                                crcValidated = false
                                log.error("S-63 SSE 16: CRC of ${file.name} after decryption and decompression ($actualCrc) does not match CATALOG.031 ($expectedCrc); the ENC may be corrupted or missing data")
                                reportWarning(app, "$cell|SSE16") {
                                    // E74: the SSE 16 body localizes the same way.
                                    app.getString(
                                        R.string.nautical_s63_error_prefix,
                                        app.getString(R.string.nautical_s63_sse16_cell, file.name)
                                    )
                                }
                                sqliteHelper.removeFile(file.absolutePath)
                            } else {
                                log.info("S-63: CRC of ${file.name} validated against CATALOG.031 ($actualCrc)")
                            }
                        }
                        if (crcValidated) {
                            opened = true
                            log.info("Successfully indexed ${file.name} to persistent storage")
                        }
                    }
                } catch (e: Exception) {
                    log.error("Failed to index chart: ${file.absolutePath}", e)
                }
                if (!S57CellFiles.isUpdateFile(file.name)) {
                    baseIndexed = opened
                } else if (opened) {
                    lastAppliedUpdate = S57CellFiles.updateNumber(file.name)
                }
            }
        }
        _notUpToDateCells.value = notUpToDate
        _indexingStatus.value = S57IndexStatus(S57IndexStatus.Kind.UP_TO_DATE, chartCount = groups.size)
    }

    /**
     * True when the file's current content has already been processed into
     * the index. Update files that only delete or modify features leave no
     * rows of their own, so "applied" is tracked per file rather than by
     * the presence of feature rows (used by the chart manager).
     */
    fun isFileIndexed(file: File): Boolean =
            sqliteHelper.isFileUpToDate(file.absolutePath, file.lastModified())

    /**
     * Queries features within the specified bounding box.
     */
    fun queryFeatures(latMin: Double, latMax: Double, lonMin: Double, lonMax: Double, acronyms: Collection<String>? = null, limit: Int = 1000): List<S57Object> {
        return sqliteHelper.queryFeatures(latMin, latMax, lonMin, lonMax, acronyms, limit = limit)
    }

    /**
     * Queries features intersecting the bounding box of the given JTS geometry.
     * Note: This performs a bounding box search in SQLite for memory efficiency.
     * Precise intersection should be handled by the caller if required.
     */
    fun queryFeatures(queryGeometry: Geometry, limit: Int = 1000): List<S57Object> {
        val env = queryGeometry.envelopeInternal
        return sqliteHelper.queryFeatures(env.minY, env.maxY, env.minX, env.maxX, limit = limit)
    }

    /**
     * Queries features of specific acronyms intersecting the bounding box of the given JTS geometry.
     * Both spatial and attribute filtering are performed in SQL.
     */
    fun queryByAcronym(queryGeometry: Geometry, acronyms: Set<String>, limit: Int = 1000): List<S57Object> {
        val env = queryGeometry.envelopeInternal
        return sqliteHelper.queryFeatures(env.minY, env.maxY, env.minX, env.maxX, acronyms, limit = limit)
    }

    fun getChartBounds(): Map<String, DoubleArray> {
        return sqliteHelper.getChartBounds()
    }

    /**
     * Closes the underlying persistent storage.
     */
    fun close() {
        sqliteHelper.close()
    }
}

/**
 * Structured indexing status; presentation text is produced by [localized] in the UI layer's locale.
 */
data class S57IndexStatus(
    val kind: Kind,
    val fileIndex: Int = 0,
    val totalFiles: Int = 0,
    val fileName: String? = null,
    val chartCount: Int = 0
) {
    enum class Kind { IDLE, NO_CHARTS, CHECKING, INDEXING, UP_TO_DATE }

    fun localized(app: net.osmand.plus.OsmandApplication): String = when (kind) {
        Kind.IDLE -> app.getString(R.string.nautical_s57_status_idle)
        Kind.NO_CHARTS -> app.getString(R.string.nautical_s57_status_no_charts)
        Kind.CHECKING -> app.getString(R.string.nautical_s57_status_checking_fmt, fileIndex, totalFiles, fileName ?: "")
        Kind.INDEXING -> app.getString(R.string.nautical_s57_status_indexing_fmt, fileIndex, totalFiles, fileName ?: "")
        Kind.UP_TO_DATE -> app.getString(R.string.nautical_s57_status_up_to_date_fmt, chartCount)
    }
}
