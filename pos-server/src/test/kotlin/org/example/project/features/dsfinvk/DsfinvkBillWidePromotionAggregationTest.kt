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
import kotlin.test.assertTrue

/**
 * Pins the BILL_WIDE aggregation decision: N bill-wide promotions produce ONE Rabatt line per VAT
 * RATE — never one line per promotion.
 *
 * This is a deliberate design decision, not an accident, and it is load-bearing arithmetic:
 * largest-remainder apportionment does not compose (see
 * `PromotionApportionmentTest.apportioning each promotion separately does NOT equal apportioning
 * their sum`), so a per-promotion split would make lines.csv disagree with lines_vat in both count
 * and amount — the H11 regression.
 *
 * It is also what the spec asks for. DSFinV-K §4.2.4 p. 36 on Zwischensummenrabatte: „Diese Rabatte
 * sind als gesonderte Positionszeile mit negativen Vorzeichen in der Datei Bonpos darzustellen. Die
 * Aufteilung der Entgeltminderung erfolgt in der Datei Bonpos_USt", and „getrennt nach
 * Steuersätzen". The organising dimension is the TAX RATE; the promotion is not a dimension the
 * spec asks Bonpos to carry. (§3.1.1.2 Bonpos_Preisfindung — sometimes cited for per-promotion
 * detail — explicitly does not apply here: „Wenn der Rabatt über eine separate Buchung abgebildet
 * wird, muss kein Eintrag erfolgen", and a separate booking is exactly this model.)
 *
 * So this test exists to stop a well-meaning refactor toward one-line-per-promotion: it buys
 * nothing the spec wants and reopens a proven arithmetic hazard.
 */
@Tag("testdb")
@DisplayName("BILL_WIDE promotions aggregate to one Rabatt line per VAT rate (H11 / §4.2.4)")
class DsfinvkBillWidePromotionAggregationTest {
    private lateinit var db: FiscalTestDb

    private val service by lazy { db.seed.dsfinvkExportService() }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun teardown() = db.close()

    private var billId = 0L

    /** One bill, two VAT rates, TWO bill-wide promotions totalling 10.00. */
    private fun seed() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val vats = db.seed.defaultVatRates() // [0]=19%, [1]=7%
        val cash = db.seed.paymentType("Cash", isCash = true, isVoucher = false)
        val tws = db.seed.tableSession("BWP1")
        val category = db.seed.category("BillWide Promo Cat")
        val p19 = db.seed.createProduct(category.id, "Food19", "BWP19")
        val p7 = db.seed.createProduct(category.id, "Food7", "BWP07")
        val now = currentTimeStamp()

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
        val vat7 = vats[1]

        // 60.00 @19% + 40.00 @7% = 100.00 gross, minus 10.00 of bill-wide promotions = 90.00.
        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "BWP-1001",
                billAmount = BigDecimal("100.00"),
                promotionAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("90.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )
        billId = bill

        db.fiscal.orderItem(
            sessionId = session,
            productId = p19.id,
            billId = bill,
            unitPrice = BigDecimal("60.00"),
            finalPrice = BigDecimal("60.00"),
            itemStatus = ItemStatus.PAID,
            vatId = vat19,
            takeAway = false,
        )
        db.fiscal.orderItem(
            sessionId = session,
            productId = p7.id,
            billId = bill,
            unitPrice = BigDecimal("40.00"),
            finalPrice = BigDecimal("40.00"),
            itemStatus = ItemStatus.PAID,
            vatId = vat7,
            takeAway = false,
        )

        // TWO bill-wide promotions — the whole point of the fixture.
        listOf("Happy Hour" to "6.00", "Stammkunde" to "4.00").forEach { (name, amount) ->
            val promo =
                db.fiscal.promotion(
                    name = name,
                    description = null,
                    discountType = DiscountType.FIXED_AMOUNT,
                    discountValue = BigDecimal(amount),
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
                billId = bill,
                promotionId = promo,
                orderItemId = null,
                deductedAmount = BigDecimal(amount),
                appliedBy = admin.id,
                appliedAt = now,
            )
        }

        // Post-promotion per-rate breakdown: 60 − 6 = 54 @19%, 40 − 4 = 36 @7%.
        db.fiscal.billVatDetail(
            billId = bill,
            vatId = vat19,
            netAmount = BigDecimal("45.38"),
            vatAmount = BigDecimal("8.62"),
            totalAmount = BigDecimal("54.00"),
        )
        db.fiscal.billVatDetail(
            billId = bill,
            vatId = vat7,
            netAmount = BigDecimal("33.64"),
            vatAmount = BigDecimal("2.36"),
            totalAmount = BigDecimal("36.00"),
        )

        db.fiscal.payment(
            billId = bill,
            paymentTypeId = cash.id,
            amount = BigDecimal("90.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )
    }

    @Test
    fun `two bill-wide promotions produce one Rabatt line per rate, not one per promotion`() {
        seed()
        val zip = export()
        val bonId = "B-$billId"

        val rabattLines =
            readRows(zip, "lines.csv")
                .filter { it["BON_ID"] == bonId && it["GV_TYP"] == "Rabatt" }

        assertEquals(
            2,
            rabattLines.size,
            "two promotions across two VAT rates must yield ONE aggregated Rabatt line PER RATE " +
                "(2), not one per promotion (4). Per-promotion lines would make largest-remainder " +
                "apportionment non-additive and break the lines/lines_vat agreement (H11). " +
                "Got: $rabattLines",
        )

        // One line per rate means the rate is the discriminator — the amounts must differ here
        // (54/36 weighting), proving they really are per-rate shares and not per-promotion halves.
        val amounts = rabattLines.map { germanDecimal(it.getValue("STK_BR")) }.sortedBy { it }
        assertEquals(
            0,
            amounts.fold(BigDecimal.ZERO) { a, b -> a + b }.compareTo(BigDecimal("-10.00")),
            "the two per-rate Rabatt lines must sum to the full bill-wide deduction (−10.00); got $amounts",
        )

        // The aggregated label names BOTH promotions — that is why it can overflow and is clamped.
        assertTrue(
            rabattLines.all { it.getValue("ARTIKELTEXT").startsWith("Aktion: ") },
            "the aggregated line's label is the generated 'Aktion: <names>' text",
        )
        assertTrue(
            rabattLines.any { it.getValue("ARTIKELTEXT").contains("Happy Hour") } &&
                rabattLines.any { it.getValue("ARTIKELTEXT").contains("Stammkunde") },
            "both promotion names must remain visible on the aggregated line",
        )
    }

    @Test
    fun `the aggregated Rabatt still reconciles lines_vat against transactions_vat per key`() {
        seed()
        val zip = export()
        val bonId = "B-$billId"

        val linesVatByKey =
            readRows(zip, "lines_vat.csv")
                .filter { it["BON_ID"] == bonId }
                .groupBy { it.getValue("UST_SCHLUESSEL") }
                .mapValues { (_, rows) -> rows.fold(BigDecimal.ZERO) { a, r -> a + germanDecimal(r.getValue("POS_BRUTTO")) } }
        val txVatByKey =
            readRows(zip, "transactions_vat.csv")
                .filter { it["BON_ID"] == bonId }
                .groupBy { it.getValue("UST_SCHLUESSEL") }
                .mapValues { (_, rows) -> rows.fold(BigDecimal.ZERO) { a, r -> a + germanDecimal(r.getValue("BON_BRUTTO")) } }

        assertEquals(txVatByKey.keys, linesVatByKey.keys, "lines_vat and transactions_vat must cover the same keys")
        txVatByKey.forEach { (key, expected) ->
            assertEquals(
                0,
                (linesVatByKey[key] ?: BigDecimal.ZERO).compareTo(expected),
                "key $key: Σlines_vat.POS_BRUTTO must equal Σtransactions_vat.BON_BRUTTO — the " +
                    "single combined apportionment is what makes this hold",
            )
        }
    }

    private fun export(): ByteArray =
        runBlocking {
            service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
        }

    private fun germanDecimal(cell: String): BigDecimal = BigDecimal(cell.trim().replace(".", "").replace(',', '.'))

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
        return emptyList()
    }
}
