package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.tableSession
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * H11 (audit 2026-07-13): every child row's POS_ZEILE must resolve to the lines.csv row it
 * belongs to. The old per-producer counters drifted as soon as a discount interleaved a
 * Rabatt line, an item-specific promotion folded inline, or a multi-rate owner tip
 * consumed extra numbers.
 */
@Tag("testdb")
@DisplayName("DSFinV-K POS_ZEILE alignment across child files (H11)")
class DsfinvkPosZeileAlignmentTest {
    private lateinit var db: FiscalTestDb

    private val service by lazy { db.seed.dsfinvkExportService() }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    @Test
    fun `child rows point at the correct lines csv positions despite an interleaved Rabatt line`() {
        var bonId = ""
        var item2Id = 0L
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 1L)
        val tws = db.seed.tableSession("ALGN1")
        val session = tws.sessionId
        val now = currentTimeStamp()
        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "9001",
                billAmount = BigDecimal("14.00"),
                paidAmount = BigDecimal("16.00"),
                tips = BigDecimal("2.00"),
                tipRecipient = TipRecipient.EMPLOYEE,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )
        bonId = "B-$bill"
        val cat = db.seed.category("Algn Cat").id
        // item1: discounted (10 → 9) → lines.csv: item1=1, Rabatt=2
        db.fiscal.orderItem(
            sessionId = session,
            productId = db.seed.createProduct(cat, "Pizza", "PIZ").id,
            unitPrice = BigDecimal("10.00"),
            finalPrice = BigDecimal("9.00"),
            discount = BigDecimal("0.90"),
            vatId = db.seed.defaultVatRates()[0],
            itemStatus = ItemStatus.PAID,
            takeAway = false,
            billId = bill,
        )
        // item2 with a priced extra → lines.csv: item2=3; tip=4
        val item2 =
            db.fiscal.orderItem(
                sessionId = session,
                productId = db.seed.createProduct(cat, "Pasta", "PAS").id,
                unitPrice = BigDecimal("4.00"),
                finalPrice = BigDecimal("5.00"),
                vatId = db.seed.defaultVatRates()[0],
                itemStatus = ItemStatus.PAID,
                takeAway = false,
                billId = bill,
            )
        item2Id = item2
        db.fiscal.itemExtra(
            orderItemId = item2,
            optionNameSnapshot = "Extra Käse",
            priceDeltaSnapshot = BigDecimal("1.00"),
            groupNameSnapshot = "Extras",
            quantity = 1,
        )

        val zip =
            runBlocking {
                service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
            }

        val lines = readRows(zip, "lines.csv").filter { it["BON_ID"] == bonId }.associateBy { it["POS_ZEILE"]!! }
        assertEquals(setOf("1", "2", "3", "4"), lines.keys, "item1, Rabatt, item2, tip")

        // subitems: item2's extra must attach to POS_ZEILE 3 (the old index+1 said 2 = the Rabatt line).
        val sub = readRows(zip, "subitems.csv").single { it["BON_ID"] == bonId }
        assertEquals("3", sub["POS_ZEILE"], "the extra belongs to item2's line, not the Rabatt line")
        assertEquals("Umsatz", lines.getValue(sub["POS_ZEILE"]!!)["GV_TYP"])

        // lines_vat: every row's POS_ZEILE must resolve, and the tip row sits on the tip line.
        val vats = readRows(zip, "lines_vat.csv").filter { it["BON_ID"] == bonId }
        assertTrue(vats.isNotEmpty())
        vats.forEach { v ->
            assertTrue(lines.containsKey(v["POS_ZEILE"]), "orphan lines_vat POS_ZEILE ${v["POS_ZEILE"]}")
        }
        val tipVat = vats.single { it["UST_SCHLUESSEL"] == "5" }
        assertEquals("4", tipVat["POS_ZEILE"], "tip VAT row must sit on the tip Bonpos line")
    }

    private fun splitCsvLine(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && inQuotes && i + 1 < line.length && line[i + 1] == '"' -> {
                    cur.append('"')
                    i++
                }
                c == '"' -> inQuotes = !inQuotes
                c == ';' && !inQuotes -> {
                    out.add(cur.toString())
                    cur.clear()
                }
                else -> cur.append(c)
            }
            i++
        }
        out.add(cur.toString())
        return out
    }

    private fun readRows(
        zip: ByteArray,
        name: String,
    ): List<Map<String, String>> {
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name.substringAfterLast('/') == name) {
                    val lines =
                        zis
                            .readBytes()
                            .decodeToString()
                            .split("\r\n")
                            .filter { it.isNotBlank() }
                    if (lines.size < 2) return emptyList()
                    val header = splitCsvLine(lines.first())
                    return lines.drop(1).map { header.zip(splitCsvLine(it)).toMap() }
                }
                entry = zis.nextEntry
            }
        }
        error("$name not found in export zip")
    }
}
