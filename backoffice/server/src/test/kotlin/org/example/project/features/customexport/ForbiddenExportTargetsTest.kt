package org.example.project.features.customexport

import org.example.project.db.testing.BaselineColumns
import org.example.project.features.customexport.domain.catalogue.ExportCatalogue
import org.example.project.features.customexport.domain.catalogue.ForbiddenExportTargets
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * No declared field may reach denied data.
 *
 * This walks the real catalogue, so it fails when someone *adds* a field into forbidden territory —
 * which is the whole point. A comment saying "do not export credentials" does not fail a build.
 */
@DisplayName("Forbidden export targets")
class ForbiddenExportTargetsTest {
    @Test
    fun `no catalogue field reaches a denied table or column`() {
        val violations =
            ExportCatalogue.subjects.flatMap { subject ->
                subject.allFields.mapNotNull { field ->
                    val table = field.table.lowercase()
                    val qualified = "$table.${field.column.lowercase()}"
                    when {
                        table in ForbiddenExportTargets.TABLES ->
                            "${subject.key}/${field.key} reads denied table '$table'"
                        ForbiddenExportTargets.deniesColumn(qualified) ->
                            "${subject.key}/${field.key} reads denied column '$qualified'"
                        else -> null
                    }
                }
            }

        if (violations.isNotEmpty()) {
            fail("Denied data is reachable through the export catalogue:\n" + violations.joinToString("\n"))
        }
    }

    /**
     * Proves the check can actually fail.
     *
     * A guard that has never rejected anything is indistinguishable from a guard that cannot. This
     * asserts the matching logic against a known-denied name rather than trusting that the catalogue
     * happening to be clean means the test works.
     */
    @Test
    fun `the denylist matches a known credential column`() {
        assertTrue("employees.password_hash" in ForbiddenExportTargets.COLUMNS)
        assertTrue(ForbiddenExportTargets.deniesColumn("employees.password_hash"))
        assertTrue("refresh_tokens" in ForbiddenExportTargets.TABLES)
    }

    /**
     * The prefix equivalent of the test above, and for the same reason.
     *
     * A prefix rule that matches nothing is the failure mode worth guarding: it looks like a control,
     * reports clean, and protects nothing. So assert it against two real TSE columns of
     * `sales_invoice` — neither of which is enumerated in [ForbiddenExportTargets.COLUMNS], so only
     * the prefix leg can be what denies them — and against a column of that same table which must
     * stay exportable, or a prefix that was accidentally too broad would also pass.
     */
    @Test
    fun `the denylist matches fiscal signature columns by prefix`() {
        assertTrue(ForbiddenExportTargets.deniesColumn("sales_invoice.tse_signature"))
        assertTrue(ForbiddenExportTargets.deniesColumn("sales_invoice.tse_qr_code_payload"))
        assertTrue("sales_invoice.tse_signature" !in ForbiddenExportTargets.COLUMNS)
        assertFalse(ForbiddenExportTargets.deniesColumn("sales_invoice.invoice_number"))
    }

    /**
     * The same for aggregates, which `allFields` does not include: an aggregate reads its table's value
     * column and, for a LIST, its order column, and a denied column summed or listed in a cell leaks as
     * surely as one selected.
     */
    @Test
    fun `no catalogue aggregate reads a denied table or column`() {
        val violations =
            ExportCatalogue.subjects.flatMap { subject ->
                (subject.allAggregates + subject.suppressedAggregates).flatMap { offering ->
                    val table = offering.table.lowercase()
                    val tableViolation =
                        listOfNotNull(
                            "${subject.key}/${offering.key} reads denied table '$table'".takeIf { table in ForbiddenExportTargets.TABLES },
                        )
                    tableViolation +
                        listOfNotNull(offering.aggregate.column, offering.aggregate.orderColumn)
                            .map { "$table.${it.lowercase()}" }
                            .filter { ForbiddenExportTargets.deniesColumn(it) }
                            .map { "${subject.key}/${offering.key} reads denied column '$it'" }
                }
            }
        assertTrue(violations.isEmpty(), violations.joinToString("\n"))
        assertTrue(
            ExportCatalogue.subjects.any { subject -> subject.allAggregates.any { it.aggregate.column != null } },
            "the catalogue offers no aggregate reading a column, so this check proves nothing",
        )
    }

    /**
     * The prefix must match the column names the schema actually has, exactly as the enumerated
     * entries must.
     *
     * A prefix spelled the Kotlin way (`sales_invoice.tse`) or against the wrong table would never
     * match, so read the real TSE columns from the fresh-install baseline schema and assert the
     * denial fires on each. This is also what will catch a *thirteenth* TSE column: the loop below
     * denies every one the table has, so a future one is covered by construction rather than by
     * somebody remembering.
     */
    @Test
    fun `every declared TSE column of sales_invoice is denied by the prefix`() {
        val tseColumns =
            BaselineColumns
                .columnsOf("sales_invoice")
                .map { "sales_invoice.$it" }
                .filter { it.substringAfter('.').startsWith("tse_") }

        assertTrue(tseColumns.isNotEmpty(), "sales_invoice declares no tse_ column; has the table moved?")
        assertTrue("sales_invoice.tse_signature" in tseColumns)
        assertTrue("sales_invoice.tse_qr_code_payload" in tseColumns)
        tseColumns.forEach { assertTrue(ForbiddenExportTargets.deniesColumn(it), "not denied: $it") }
    }

    /**
     * The denylist strings must be column names the schema actually has.
     *
     * The check above compares table and column names; if a denied entry were spelled the Kotlin way
     * (`passwordHash`) or with the wrong table (`terminal` for `terminals`) it would never match
     * anything and the guard would pass forever while protecting nothing. So check three real denied
     * columns against the fresh-install baseline schema, and assert the denylist holds them.
     */
    @Test
    fun `denied column names are columns of the baseline schema`() {
        assertEquals("employees.password_hash", "employees.${baseline("employees", "password_hash")}")
        assertEquals("terminals.device_token_hash", "terminals.${baseline("terminals", "device_token_hash")}")
        assertTrue(
            ForbiddenExportTargets.COLUMNS.containsAll(
                setOf("employees.password_hash", "terminals.device_token_hash"),
            ),
        )
        assertEquals("sales_invoice.tse_signature", "sales_invoice.${baseline("sales_invoice", "tse_signature")}")
    }

    /**
     * [column], checked to be a column of [table] in the fresh-install baseline schema, so a rename
     * cannot leave a test here naming a column that no longer exists.
     */
    private fun baseline(
        table: String,
        column: String,
    ): String {
        assertTrue(column in BaselineColumns.columnsOf(table), "$table.$column is not a column of the baseline schema")
        return column
    }
}
