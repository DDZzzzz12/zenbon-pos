package org.example.project.features.customexport

import org.example.project.features.customexport.data.query.KotlinReduction
import org.example.project.features.customexport.domain.catalogue.AggregateFunction
import org.example.project.features.customexport.domain.catalogue.ExportAggregate
import org.example.project.features.customexport.domain.catalogue.ExportFieldType
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `LIST` and money/number reductions, done in Kotlin on every engine (money is never summed in SQL). */
@DisplayName("Kotlin reductions of export aggregates")
class KotlinReductionTest {
    @Test
    fun `LIST keeps the order, drops nulls and joins with a comma`() {
        assertEquals(
            "DE02, DE01, DE03",
            KotlinReduction.reduce(AggregateFunction.LIST, ExportFieldType.TEXT, listOf("DE02", null, "DE01", "DE03")),
        )
    }

    @Test
    fun `LIST of nothing is null, a blank cell`() {
        assertNull(KotlinReduction.reduce(AggregateFunction.LIST, ExportFieldType.TEXT, listOf(null)))
    }

    @Test
    fun `SUM is exact decimal arithmetic`() {
        assertEquals(BigDecimal("0.30"), KotlinReduction.reduce(AggregateFunction.SUM, ExportFieldType.MONEY, listOf("0.10", "0.20")))
        assertEquals(
            BigDecimal("100000000000000.00"),
            KotlinReduction.reduce(AggregateFunction.SUM, ExportFieldType.MONEY, listOf("99999999999999.99", "0.01")),
        )
    }

    @Test
    fun `SUM of no value is null, not zero`() {
        assertNull(KotlinReduction.reduce(AggregateFunction.SUM, ExportFieldType.MONEY, emptyList()))
        assertNull(KotlinReduction.reduce(AggregateFunction.SUM, ExportFieldType.MONEY, listOf(null, null)))
    }

    @Test
    fun `MIN and MAX compare numerically, not lexically`() {
        val values = listOf("10.00", "9.00", "-1.50")
        assertEquals(BigDecimal("-1.50"), KotlinReduction.reduce(AggregateFunction.MIN, ExportFieldType.NUMBER, values))
        assertEquals(BigDecimal("10.00"), KotlinReduction.reduce(AggregateFunction.MAX, ExportFieldType.NUMBER, values))
        assertEquals(BigDecimal("9.00"), KotlinReduction.reduce(AggregateFunction.MIN, ExportFieldType.MONEY, listOf("10.00", "9.00")))
    }

    @Test
    fun `LIST and money or number SUM, MIN and MAX are Kotlin-reduced, COUNT and date bounds are not`() {
        fun agg(
            function: AggregateFunction,
            type: ExportFieldType,
        ) = ExportAggregate("k", function, if (function == AggregateFunction.COUNT) null else "c", "L", type)

        assertTrue(KotlinReduction.isKotlinReduced(agg(AggregateFunction.LIST, ExportFieldType.TEXT)))
        assertTrue(KotlinReduction.isKotlinReduced(agg(AggregateFunction.SUM, ExportFieldType.MONEY)))
        assertTrue(KotlinReduction.isKotlinReduced(agg(AggregateFunction.SUM, ExportFieldType.NUMBER)))
        assertTrue(KotlinReduction.isKotlinReduced(agg(AggregateFunction.MIN, ExportFieldType.MONEY)))
        assertTrue(KotlinReduction.isKotlinReduced(agg(AggregateFunction.MAX, ExportFieldType.NUMBER)))
        assertFalse(KotlinReduction.isKotlinReduced(agg(AggregateFunction.COUNT, ExportFieldType.NUMBER)))
        assertFalse(KotlinReduction.isKotlinReduced(agg(AggregateFunction.MIN, ExportFieldType.DATE)))
        assertFalse(KotlinReduction.isKotlinReduced(agg(AggregateFunction.MAX, ExportFieldType.DATE)))
    }
}
