package org.example.project.features.customexport

import org.example.project.db.EngineKind
import org.example.project.features.customexport.data.query.DetailQuery
import org.example.project.features.customexport.data.query.ExportDetailReducer
import org.example.project.features.customexport.data.query.ExportSqlRenderer
import org.example.project.features.customexport.data.query.RenderedSql
import org.example.project.features.customexport.domain.catalogue.AggregateFunction
import org.example.project.features.customexport.domain.catalogue.ExportFieldType
import org.example.project.features.customexport.domain.catalogue.RelationHop
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Review focus 4: more than 500 root rows with a Kotlin-reduced column. The detail query is issued in
 * chunks of 500 anchors, and every value must land on its own row across a chunk border.
 */
@DisplayName("Export detail queries are chunked")
class ExportDetailChunkingTest {
    private val toAccounts = RelationHop("supplier_bank_account", "business_partner", "id", "supplier_bank_account", "partner_id")

    private fun template(anchors: List<Any>) =
        DetailQuery(
            hops = listOf(toAccounts),
            valueTable = "supplier_bank_account",
            valueColumn = "iban",
            orderTable = "supplier_bank_account",
            orderColumn = "iban",
            scope = null,
            anchors = anchors,
        )

    /** A fake detail source: two values per anchor, `IBAN-<n>-a`/`-b`, returned for the anchors bound. */
    private class FakeDetails {
        val chunkSizes = mutableListOf<Int>()

        fun fetch(sql: RenderedSql): List<Pair<Any, String?>> {
            chunkSizes += sql.parameters.size
            return sql.parameters.flatMap { anchor -> listOf(anchor!! to "IBAN-$anchor-a", anchor to "IBAN-$anchor-b") }
        }
    }

    @Test
    fun `1201 anchors are fetched as 500, 500 and 201 and attached to their own rows`() {
        val fake = FakeDetails()
        val reducer = ExportDetailReducer(ExportSqlRenderer(EngineKind.POSTGRES), fake::fetch)
        val anchors = (1..1201).map { it.toString() }

        val reduced = reducer.reduce(template(anchors), AggregateFunction.LIST, ExportFieldType.TEXT)

        assertEquals(listOf(500, 500, 201), fake.chunkSizes)
        assertEquals(1201, reduced.size)
        listOf(1, 500, 501, 1000, 1001, 1201).forEach { n ->
            assertEquals("IBAN-$n-a, IBAN-$n-b", reduced["$n"], "row $n")
        }
    }

    @Test
    fun `an anchor with no detail row gets no value`() {
        val reducer =
            ExportDetailReducer(ExportSqlRenderer(EngineKind.POSTGRES)) { listOf<Pair<Any, String?>>("1" to "0.10", "1" to "0.20") }

        val reduced = reducer.reduce(template(listOf("1", "2")), AggregateFunction.SUM, ExportFieldType.MONEY)

        assertEquals(BigDecimal("0.30"), reduced["1"])
        assertFalse(reduced.containsKey("2"))
    }

    @Test
    fun `no anchors means no query`() {
        val fake = FakeDetails()
        val reducer = ExportDetailReducer(ExportSqlRenderer(EngineKind.POSTGRES), fake::fetch)

        assertEquals(emptyMap(), reducer.reduce(template(emptyList()), AggregateFunction.LIST, ExportFieldType.TEXT))
        assertEquals(emptyList(), fake.chunkSizes)
    }
}
