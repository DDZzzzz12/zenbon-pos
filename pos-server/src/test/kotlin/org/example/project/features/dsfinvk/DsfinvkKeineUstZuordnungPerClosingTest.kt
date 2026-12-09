package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.firstShopOrNull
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

/**
 * Round-3 STAM-3: KEINE_UST_ZUORDNUNG in cashregister.csv is a PER-Kassenabschluss flag —
 * set to "1" only for the closing whose own rows use VAT key 7 (UmsatzsteuerNichtErmittelbar),
 * empty for the others. It was previously blanket-stamped across every register row whenever
 * any closing in the range used key 7.
 */
@Tag("testdb")
@DisplayName("DSFinV-K KEINE_UST_ZUORDNUNG per closing (round-3 STAM-3)")
class DsfinvkKeineUstZuordnungPerClosingTest {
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
    fun `only the closing that used VAT key 7 is flagged`() {
        val admin = db.seed.admin()
        val shop = db.seed.firstShopOrNull() ?: db.seed.shop()
        val now = currentTimeStamp()
        val cat = db.seed.category("K7 Cat")
        val vat19 = db.seed.defaultVatRates()[0]
        // 13 % is not a configured Anlage-2 rate → getVatKey(0.13) == 7 (NICHT_ERMITTELBAR).
        val vat13 =
            db.seed.vat("K7", "Odd", "0.1300")

        fun closing(nummer: Long) =
            db.fiscal.zBon(
                shopId = shop.shopId,
                employeeId = admin.id,
                startTime = now,
                endTime = now,
                cancelledAmount = BigDecimal.ZERO,
                totalDiscounts = BigDecimal.ZERO,
                totalPosRevenue = BigDecimal.ZERO,
                adminTip = BigDecimal.ZERO,
                openingBalance = BigDecimal.ZERO,
                expenses = BigDecimal.ZERO,
                cashRevenue = BigDecimal.ZERO,
                closingBalance = BigDecimal.ZERO,
                createdAt = now,
                trainingRevenue = BigDecimal.ZERO,
                trainingBillCount = 0,
                refundAmount = BigDecimal.ZERO,
                stornoBillCount = 0,
                zbonNummer = nummer,
            )

        fun bill(
            zBon: Long,
            tag: String,
            vat: String,
        ) {
            val tws = db.seed.tableSession("K7-$tag")
            val session = tws.sessionId
            val b =
                db.fiscal.bill(
                    employeeId = admin.id,
                    tableSessionId = session,
                    billNumber = "K7-$tag",
                    billAmount = BigDecimal("10.00"),
                    paidAmount = BigDecimal("10.00"),
                    tips = BigDecimal.ZERO,
                    startTime = now,
                    endTime = now,
                    zBonId = zBon,
                )
            db.fiscal.orderItem(
                sessionId = session,
                productId = db.seed.createProduct(cat.id, "P-$tag", "P-$tag").id,
                unitPrice = BigDecimal("10.00"),
                finalPrice = BigDecimal("10.00"),
                vatId = vat,
                itemStatus = ItemStatus.PAID,
                takeAway = false,
                billId = b,
            )
        }

        val z1 = closing(1L)
        val z2 = closing(2L)
        bill(z1, "A", vat19) // normal 19 % → no key 7
        bill(z2, "B", vat13) // 13 % → key 7 in closing 2 only

        val zip =
            runBlocking {
                service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
            }
        val rows = readRows(zip, "cashregister.csv").associateBy { it["Z_NR"] }
        assertEquals("", rows["1"]!!["KEINE_UST_ZUORDNUNG"], "closing 1 used no key 7")
        assertEquals("1", rows["2"]!!["KEINE_UST_ZUORDNUNG"], "closing 2 used key 7")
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
