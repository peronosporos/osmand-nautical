package net.osmand.plus.plugins.nautical.s57

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM tests for the chart-manager display order and the import acceptance
 * filter added in the S57/S63 managers round (U39).
 */
class S57CellFilesImportOrderTest {

    private fun file(name: String): File = File(name)

    @Test
    fun managerSortsBaseCellBeforeItsUpdates() {
        // Regression: the old manager comparator used the inverted
        // !isUpdateFile key and listed updates before their base cell.
        val sorted = S57CellFiles.sortForManager(
                listOf(
                        file("GB100001.003"),
                        file("GB100001.001"),
                        file("GB100001.000"),
                        file("GB100001.010"),
                        file("GB100001.002")
                )
        )
        assertEquals(
                listOf("GB100001.000", "GB100001.001", "GB100001.002", "GB100001.003", "GB100001.010"),
                sorted.map { it.name }
        )
    }

    @Test
    fun managerSortsCellGroupsAlphabetically() {
        val sorted = S57CellFiles.sortForManager(
                listOf(
                        file("US4AK11M.000"),
                        file("GB100001.001"),
                        file("GB100001.000"),
                        file("DE460020.000")
                )
        )
        assertEquals(
                listOf("DE460020.000", "GB100001.000", "GB100001.001", "US4AK11M.000"),
                sorted.map { it.name }
        )
    }

    @Test
    fun managerSortsUpdatesByAscendingNumberNotLexicographically() {
        // .010 must come after .003 even though "010" > "003" only when
        // compared numerically; lexicographic sorting would also work here,
        // but .100 vs .020 would not ("020" < "100" numerically).
        val sorted = S57CellFiles.sortForManager(
                listOf(file("GB100001.100"), file("GB100001.020"), file("GB100001.000"))
        )
        assertEquals(
                listOf("GB100001.000", "GB100001.020", "GB100001.100"),
                sorted.map { it.name }
        )
    }

    @Test
    fun managerSortsCatalogFileWithItsOwnCellGroup() {
        val sorted = S57CellFiles.sortForManager(
                listOf(file("GB100001.031"), file("CATALOG.031"), file("GB100001.000"))
        )
        // CATALOG is its own cell name ("CATALOG"), so it groups separately
        // and sorts alphabetically before "GB100001".
        assertEquals(
                listOf("CATALOG.031", "GB100001.000", "GB100001.031"),
                sorted.map { it.name }
        )
    }

    @Test
    fun managerSortIsStableForRepeatedPasses() {
        val files = listOf(file("GB100001.000"), file("GB100001.002"), file("AA100001.000"))
        assertEquals(
                S57CellFiles.sortForManager(files).map { it.name },
                S57CellFiles.sortForManager(files.reversed()).map { it.name }
        )
    }

    @Test
    fun importAcceptsBaseUpdateCatalogAndSignatureFiles() {
        // Base cells (both plain and S-63 encrypted containers).
        assertTrue(S57CellFiles.isImportableExchangeFile("GB100001.000"))
        assertTrue(S57CellFiles.isImportableExchangeFile("US4AK11M.ENC"))
        // Update files.
        assertTrue(S57CellFiles.isImportableExchangeFile("GB100001.001"))
        assertTrue(S57CellFiles.isImportableExchangeFile("GB100001.999"))
        // Catalogue.
        assertTrue(S57CellFiles.isImportableExchangeFile("CATALOG.031"))
        // S-63 signature files (band letters I-N in the third position).
        assertTrue(S57CellFiles.isImportableExchangeFile("GBI00001.000"))
        assertTrue(S57CellFiles.isImportableExchangeFile("XXM00001.ENC"))
    }

    @Test
    fun importRejectsNonExchangeSetFiles() {
        // Previously ANY picked file was copied into the ENC directory and
        // counted as an imported chart.
        assertFalse(S57CellFiles.isImportableExchangeFile("readme.txt"))
        assertFalse(S57CellFiles.isImportableExchangeFile("chart.pdf"))
        assertFalse(S57CellFiles.isImportableExchangeFile("permit.txt"))
        assertFalse(S57CellFiles.isImportableExchangeFile("photo.jpg"))
        assertFalse(S57CellFiles.isImportableExchangeFile(""))
    }

    @Test
    fun importRejectsDotfilesAndOddExtensions() {
        // ".000" has an empty stem and is not a chart; "GB100001.0000" has a
        // 4-digit extension that is neither base, update nor catalogue.
        assertFalse(S57CellFiles.isImportableExchangeFile(".000"))
        assertFalse(S57CellFiles.isImportableExchangeFile("GB100001.0000"))
        assertFalse(S57CellFiles.isImportableExchangeFile("GB100001"))
    }
}
