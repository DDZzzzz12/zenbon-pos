package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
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
 * Round-3 BKOPF-3/BPOS-1/CONT-4: the item-cancellation reference row (references.csv) carries
 * POS_ZEILE = "1" (the referencing Cancellation Vorgang's own single line, index.xml line 1598)
 * and resolves the cancellation's closing via the same membership pattern as the cancellation
 * transactions producer — never a fabricated Z_NR = 0.
 *
 * This branch is unreachable through the service guards (a billed item can't hold a
 * cancellation), so the fixture seeds the raw entities directly.
 */
@Tag("testdb")
@DisplayName("DSFinV-K item-cancellation reference (round-3 BKOPF-3/BPOS-1/CONT-4)")
class DsfinvkItemCancellationReferenceTest {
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
    fun `reference row uses POS_ZEILE 1 and never Z_NR 0`() {
        var cancellationBonId = ""
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 1L)
        val tws = db.seed.tableSession("ICR1")
        val session = tws.sessionId
        val now = currentTimeStamp()
        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "ICR-1",
                billAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("10.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )
        val cat = db.seed.category("ICR Cat").id
        val vat = db.seed.defaultVatRates()[0]
        // A first billed item so the cancelled one is NOT at Bonpos line 1 — this makes
        // POS_ZEILE="1" discriminate the referencing-Vorgang rule from the old behavior
        // (which stamped the ORIGINAL line's number, here 2).
        db.fiscal.orderItem(
            sessionId = session,
            productId = db.seed.createProduct(cat, "Wasser", "WASSER").id,
            unitPrice = BigDecimal("5.00"),
            finalPrice = BigDecimal("5.00"),
            vatId = vat,
            itemStatus = ItemStatus.PAID,
            takeAway = false,
            billId = bill,
        )
        // A BILLED item that (contrary to the service guards) also holds a cancellation.
        val item =
            db.fiscal.orderItem(
                sessionId = session,
                productId = db.seed.createProduct(cat, "Cola", "COLA").id,
                unitPrice = BigDecimal("10.00"),
                finalPrice = BigDecimal("10.00"),
                vatId = vat,
                itemStatus = ItemStatus.PAID,
                takeAway = false,
                billId = bill,
            )
        val cancellation =
            db.fiscal.cancellation(
                orderItemId = item,
                reason = "seeded",
                employeeId = admin.id,
                createdAt = now,
                zBonId = zBon,
                tseSigningStatus = TseSigningStatus.PENDING,
                isTraining = false,
            )
        cancellationBonId = "C-$cancellation"

        val refs = readRows(export(), "references.csv").filter { it["BON_ID"] == cancellationBonId }
        assertTrue(refs.isNotEmpty(), "the item-cancellation reference row must be emitted")
        val ref = refs.single()
        assertEquals("1", ref["POS_ZEILE"], "POS_ZEILE is the referencing Cancellation's own single line")
        assertTrue(
            readRows(export(), "references.csv").none { it["Z_NR"] == "0" },
            "no reference row may carry a fabricated Z_NR 0",
        )
    }

    private fun export(): ByteArray =
        runBlocking {
            service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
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
                    val header = lines.first().split(";").map { it.trim('"') }
                    return lines.drop(1).map { line ->
                        header.zip(line.split(";").map { it.trim('"') }).toMap()
                    }
                }
                entry = zis.nextEntry
            }
        }
        error("$name not found")
    }
}
