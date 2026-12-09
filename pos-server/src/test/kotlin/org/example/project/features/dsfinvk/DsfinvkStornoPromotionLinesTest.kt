package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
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

/**
 * Bonpos-level twin of round-3 KABS-2 (KABS-2b). A storno reverse bill re-emits the ORIGINAL's
 * items (negated via resolveOrderItems) but carries NO BillPromotion rows of its own. The
 * per-Beleg lines.csv / lines_vat.csv producers must therefore resolve promotions on the
 * original bill (via sourceBillId, like the voucher block) so the reversing Rabatt line is
 * emitted — otherwise Σ lines(MENGE×STK_BR) for the reverse bill is off by the promotion amount
 * vs. its transactions.csv UMS_BRUTTO, and lines_vat likewise doesn't net per (BON_ID, key).
 */
@Tag("testdb")
@DisplayName("DSFinV-K promotion — storno lines/lines_vat reverse the Rabatt line (KABS-2b)")
class DsfinvkStornoPromotionLinesTest {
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

    private var reverseBillId = 0L

    private fun seed() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val vats = db.seed.defaultVatRates()
        val cash = db.seed.paymentType("Cash", isCash = true, isVoucher = false)
        val tws = db.seed.tableSession("SPL1")
        val category = db.seed.category("Storno Promo Lines Cat")
        val product = db.seed.createProduct(category.id, "Storno Promo Lines Product", "SPL001")
        val now = currentTimeStamp()

        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-SPL-TEST",
            registeredAt = now,
            lastSeenAt = now,
        )

        val zBon =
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
                zbonNummer = 1L,
            )

        val session = tws.sessionId
        val vat19 = vats[0]

        // Sale: 100.00 item, BILL_WIDE promotion deducting 20.00, 80.00 cash.
        val originalBill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "SPL-1001",
                billAmount = BigDecimal("100.00"),
                promotionAmount = BigDecimal("20.00"),
                paidAmount = BigDecimal("80.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )
        // Reverse bill: all amounts negated. Carries NO BillPromotion row.
        val reverseBill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "SPL-2002",
                billAmount = BigDecimal("-100.00"),
                promotionAmount = BigDecimal("-20.00"),
                paidAmount = BigDecimal("-80.00"),
                tips = BigDecimal.ZERO,
                deletedBillId = originalBill,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )
        reverseBillId = reverseBill

        db.fiscal.orderItem(
            sessionId = session,
            productId = product.id,
            billId = originalBill,
            unitPrice = BigDecimal("100.00"),
            finalPrice = BigDecimal("100.00"),
            itemStatus = ItemStatus.PAID,
            vatId = vat19,
            takeAway = false,
        )

        // Post-promo VAT breakdown on the ORIGINAL bill (100.00 item − 20.00 bill-wide promo =
        // 80.00 gross @ 19%). transactions_vat sources this via sourceBillId; the reverse bill
        // has none of its own.
        db.fiscal.billVatDetail(
            billId = originalBill,
            vatId = vat19,
            netAmount = BigDecimal("67.23"),
            vatAmount = BigDecimal("12.77"),
            totalAmount = BigDecimal("80.00"),
        )

        db.fiscal.payment(
            billId = originalBill,
            paymentTypeId = cash.id,
            amount = BigDecimal("80.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.REFUNDED,
            paymentTime = now,
            refundTime = now,
            refundedBillId = reverseBill,
        )

        val promotion =
            db.fiscal.promotion(
                name = "20 EUR off bill",
                description = null,
                discountType = DiscountType.FIXED_AMOUNT,
                discountValue = BigDecimal("20.00"),
                scope = PromotionScope.BILL_WIDE,
                targetProductId = null,
                isMultiUse = false,
                validFrom = now,
                validUntil = null,
                isActive = true,
                createdBy = admin.id,
                createdAt = now,
            )
        db.fiscal.billPromotion(
            billId = originalBill,
            promotionId = promotion,
            orderItemId = null,
            deductedAmount = BigDecimal("20.00"),
            appliedBy = admin.id,
            appliedAt = now,
        )
    }

    private fun export(): ByteArray =
        runBlocking {
            service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
        }

    /** Parse a German-formatted decimal cell (thousands '.', decimal ','). */
    private fun germanDecimal(cell: String): BigDecimal = BigDecimal(cell.trim().replace(".", "").replace(',', '.'))

    @Test
    fun `storno reverse bill lines sum to its UMS_BRUTTO and lines_vat nets per key`() {
        seed()
        val zip = export()
        val bonId = "B-$reverseBillId"

        // Σ lines(MENGE × STK_BR) for the reverse bill == its transactions.csv UMS_BRUTTO.
        val lines = readRows(zip, "lines.csv").filter { it["BON_ID"] == bonId }
        val lineSum =
            lines.fold(BigDecimal.ZERO) { acc, row ->
                acc + germanDecimal(row.getValue("MENGE")) * germanDecimal(row.getValue("STK_BR"))
            }
        val umsBrutto =
            germanDecimal(
                readRows(zip, "transactions.csv").single { it["BON_ID"] == bonId }.getValue("UMS_BRUTTO"),
            )
        assertEquals(
            0,
            lineSum.compareTo(umsBrutto),
            "Σ lines(MENGE×STK_BR)=$lineSum must equal UMS_BRUTTO=$umsBrutto for $bonId; lines=$lines",
        )

        // lines_vat.csv per-key POS_BRUTTO sum == transactions_vat.csv per-key BON_BRUTTO.
        val linesVatByKey =
            readRows(zip, "lines_vat.csv")
                .filter { it["BON_ID"] == bonId }
                .groupBy { it.getValue("UST_SCHLUESSEL") }
                .mapValues { (_, rows) -> rows.fold(BigDecimal.ZERO) { acc, r -> acc + germanDecimal(r.getValue("POS_BRUTTO")) } }
        val txVatByKey =
            readRows(zip, "transactions_vat.csv")
                .filter { it["BON_ID"] == bonId }
                .groupBy { it.getValue("UST_SCHLUESSEL") }
                .mapValues { (_, rows) -> rows.fold(BigDecimal.ZERO) { acc, r -> acc + germanDecimal(r.getValue("BON_BRUTTO")) } }

        assertEquals(
            txVatByKey.keys,
            linesVatByKey.keys,
            "lines_vat keys must match transactions_vat keys for $bonId",
        )
        txVatByKey.forEach { (key, expected) ->
            val actual = linesVatByKey[key] ?: BigDecimal.ZERO
            assertEquals(
                0,
                actual.compareTo(expected),
                "lines_vat POS_BRUTTO=$actual must equal transactions_vat BON_BRUTTO=$expected for key $key on $bonId",
            )
        }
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
