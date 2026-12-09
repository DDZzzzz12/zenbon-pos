package org.example.project.db

import org.example.project.db.testing.BaselineColumns
import org.example.project.fiscal.db.FiscalDecimalScales
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [FiscalDecimalScales] is what the SQLite `DecimalTextAdapter`s round to, so each of its scales must be production's:
 * the `digits=` of the same `numeric` column in the fresh-install baseline snapshot. No database is started.
 */
class FiscalDecimalScalesBaselineTest {
    @Test
    fun `every listed scale is the baseline scale of a numeric column`() {
        val baseline = BaselineColumns.numericScales()
        val wrong = FiscalDecimalScales.ALL.filter { (column, scale) -> baseline[column] != scale }
        assertEquals(emptyMap(), wrong.mapValues { (column, scale) -> "listed $scale, baseline ${baseline[column]}" })
    }

    @Test
    fun `every numeric column of a listed table is listed`() {
        val tables =
            FiscalDecimalScales.ALL.keys
                .map { it.substringBefore('.') }
                .toSet()
        val missing = BaselineColumns.numericScales().keys.filter { it.substringBefore('.') in tables && it !in FiscalDecimalScales.ALL }
        assertEquals(emptyList(), missing)
    }
}
