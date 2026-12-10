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
import java.io.File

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
     * SSE 27): a previous update is missing, so the cell is not up to date
     * and a standing warning is required while it is displayed.
     */
    val notUpToDateCells: StateFlow<Set<String>> = _notUpToDateCells.asStateFlow()
    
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
                var opened = false
                try {
                    log.info("Indexing S-63/S-57 chart: ${file.name} (Changed or New)")
                    val stream = S63BridgeStream.open(file, app)
                    if (stream != null) {
                        val reader = S57FileReader(stream)
                        sqliteHelper.addFeaturesStreaming(file.absolutePath, lastModified, reader)
                        opened = true
                        log.info("Successfully indexed ${file.name} to persistent storage")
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
