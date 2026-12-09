package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.bill.TipRecipient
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
import kotlin.test.assertNotNull

/**
 * Pins INV-F2 (round 3): the DSFinV-K export's OWNER-tip apportionment (`apportionOwnerTip`) must
 * weight the tip by the POST-promotion per-rate totals — exactly what `BillServiceImpl.createBill`
 * feeds `PromotionApportionment` when folding the tip into `BillVatDetail` (the authoritative
 * source of `transactions_vat`). Weighting the RAW `finalPrice` sums (the pre-fix behaviour)
 * diverged as soon as a bill combined a promotion + owner tip + ≥2 VAT rates: `lines_vat` and
 * `businesscases` drifted from the signed `transactions_vat` per (BON_ID, UST_SCHLUESSEL).
 *
 * Fixture: items 10.00 @19% and 10.00 @7%, an ITEM_SPECIFIC promotion −5.00 on the 19% item, a
 * 1.00 OWNER tip. `BillServiceImpl` post-promotion weights are {19%: 5.00, 7%: 10.00}; the 1.00 tip
 * apportioned over those by largest-remainder gives {19%: 0.33, 7%: 0.67}, so the authoritative
 * `BillVatDetail` brutto is {19%: 5.33, 7%: 10.67} (seeded below exactly as the service produces).
 *
 * With RAW weights {19%: 10, 7%: 10} the export would split the tip 0.50/0.50 → key-1 lines_vat
 * 10 − 5 + 0.50 = 5.50 vs transactions_vat 5.33 (FAIL). The fix makes the export reproduce the
 * post-promotion weights so both surfaces agree per key.
 */
@Tag("testdb")
@DisplayName("DSFinV-K export — owner-tip apportionment uses post-promotion weights (INV-F2)")
class DsfinvkOwnerTipPromotionWeightsTest {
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
    fun `owner tip over a promo + two VAT rates - lines_vat matches transactions_vat per key`() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val vats = db.seed.defaultVatRates()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val tws = db.seed.tableSession("OTPW1")
        val category = db.seed.category("Owner Tip Promo Cat")
        val product = db.seed.createProduct(category.id, "Owner Tip Promo Product", "OTP001")
        val now = currentTimeStamp()

        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-OTPW-TEST",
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
        val vat7 = vats[1]

        // Sale: 10.00 @19% and 10.00 @7% items, ITEM_SPECIFIC promo −5.00 on the 19% item,
        // 1.00 OWNER tip. paidAmount = Σ finalPrice(20.00) − promo(5.00) + tips(1.00) = 16.00.
        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "OTPW-A",
                billAmount = BigDecimal("20.00"),
                promotionAmount = BigDecimal("5.00"),
                paidAmount = BigDecimal("16.00"),
                tips = BigDecimal("1.00"),
                tipRecipient = TipRecipient.OWNER,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )

        val item19 =
            db.fiscal.orderItem(
                sessionId = session,
                productId = product.id,
                billId = bill,
                unitPrice = BigDecimal("10.00"),
                finalPrice = BigDecimal("10.00"),
                itemStatus = ItemStatus.PAID,
                vatId = vat19,
                takeAway = false,
            )

        db.fiscal.orderItem(
            sessionId = session,
            productId = product.id,
            billId = bill,
            unitPrice = BigDecimal("10.00"),
            finalPrice = BigDecimal("10.00"),
            itemStatus = ItemStatus.PAID,
            vatId = vat7,
            takeAway = false,
        )

        val promotion =
            db.fiscal.promotion(
                name = "5 EUR off the 19% item",
                description = null,
                discountType = DiscountType.FIXED_AMOUNT,
                discountValue = BigDecimal("5.00"),
                scope = PromotionScope.ITEM_SPECIFIC,
                targetProductId = product.id,
                isMultiUse = false,
                validFrom = now,
                validUntil = null,
                isActive = true,
                createdBy = admin.id,
                createdAt = now,
            )
        db.fiscal.billPromotion(
            billId = bill,
            promotionId = promotion,
            orderItemId = item19,
            deductedAmount = BigDecimal("5.00"),
            appliedBy = admin.id,
            appliedAt = now,
        )

        // Authoritative transactions_vat side: seed BillVatDetail EXACTLY as BillServiceImpl
        // produces it — post-promotion per-rate totals {19%: 5.00, 7%: 10.00} with the 1.00 tip
        // apportioned by largest-remainder {19%: 0.33, 7%: 0.67} → brutto {19%: 5.33, 7%: 10.67}.
        // net = total / (1 + rate) at scale 2 HALF_UP; vat = total − net (mirrors createBillVat).
        db.fiscal.billVatDetail(
            billId = bill,
            vatId = vat19,
            totalAmount = BigDecimal("5.33"),
            netAmount = BigDecimal("4.48"), // 5.33 / 1.19
            vatAmount = BigDecimal("0.85"),
        )
        db.fiscal.billVatDetail(
            billId = bill,
            vatId = vat7,
            totalAmount = BigDecimal("10.67"),
            netAmount = BigDecimal("9.97"), // 10.67 / 1.07
            vatAmount = BigDecimal("0.70"),
        )

        db.fiscal.payment(
            billId = bill,
            paymentTypeId = cash.id,
            amount = BigDecimal("16.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        val zip =
            runBlocking {
                service.generateExport(
                    DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"),
                )
            }

        val transactionsCsv = readZipEntry(zip, "transactions.csv")
        assertNotNull(transactionsCsv, "transactions.csv must be present in the export ZIP")
        val linesVatCsv = readZipEntry(zip, "lines_vat.csv")
        assertNotNull(linesVatCsv, "lines_vat.csv must be present in the export ZIP")
        val transactionsVatCsv = readZipEntry(zip, "transactions_vat.csv")
        assertNotNull(transactionsVatCsv, "transactions_vat.csv must be present in the export ZIP")

        val transactionRows = parseCsv(transactionsCsv)
        val linesVatRows = parseCsv(linesVatCsv)
        val transactionsVatRows = parseCsv(transactionsVatCsv)
        assertEquals(1, transactionRows.size, "fixture builds exactly one Beleg")

        val bonId = transactionRows.first()["BON_ID"]!!

        // Per (BON_ID, UST_SCHLUESSEL): Σ lines_vat.POS_BRUTTO must equal transactions_vat.BON_BRUTTO.
        // key 1 = 19% (expected 5.33), key 2 = 7% (expected 10.67).
        val expectedByKey = mapOf("1" to BigDecimal("5.33"), "2" to BigDecimal("10.67"))
        expectedByKey.forEach { (key, expected) ->
            val sumLinesVat =
                linesVatRows
                    .filter { it["BON_ID"] == bonId && it["UST_SCHLUESSEL"] == key }
                    .sumOf { parseAmount(it["POS_BRUTTO"]!!) }
            val sumTxVat =
                transactionsVatRows
                    .filter { it["BON_ID"] == bonId && it["UST_SCHLUESSEL"] == key }
                    .sumOf { parseAmount(it["BON_BRUTTO"]!!) }

            assertEquals(
                0,
                sumTxVat.compareTo(expected),
                "sanity: transactions_vat.BON_BRUTTO for key=$key must be $expected; got $sumTxVat",
            )
            assertEquals(
                0,
                sumLinesVat.compareTo(sumTxVat),
                "Σ(lines_vat.POS_BRUTTO) for (BON_ID=$bonId, key=$key) ($sumLinesVat) must equal " +
                    "transactions_vat.BON_BRUTTO ($sumTxVat)",
            )
        }
    }

    /**
     * An OWNER tip on a bill a promotion discounted to zero is still TrinkgeldAG — taxable at the
     * rate of the underlying supply (Anhang I p. 120), which a zero price does not change. Every
     * DSFinV-K surface must carry it at the item rate (key 1), and nothing may land in key 5, the
     * "Nicht steuerbar" key that belongs to an EMPLOYEE tip.
     *
     * Fixture: one 20.00 @19% item, a 20.00 FIXED_AMOUNT bill-wide promotion, a 3.00 OWNER tip,
     * paid 3.00. `BillVatDetail` is seeded as the service produces it: {19%: 3.00 = 2.52 + 0.48}.
     */
    @Test
    fun `owner tip on a fully discounted bill - carried at the item rate on every surface, never key 5`() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val vats = db.seed.defaultVatRates()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val tws = db.seed.tableSession("OTFD1")
        val category = db.seed.category("Owner Tip Full Discount Cat")
        val product = db.seed.createProduct(category.id, "Owner Tip Full Discount Product", "OTFD001")
        val now = currentTimeStamp()

        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-OTFD-TEST",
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

        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "OTFD-A",
                billAmount = BigDecimal("20.00"),
                promotionAmount = BigDecimal("20.00"),
                paidAmount = BigDecimal("3.00"),
                tips = BigDecimal("3.00"),
                tipRecipient = TipRecipient.OWNER,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )
        db.fiscal.orderItem(
            sessionId = session,
            productId = product.id,
            billId = bill,
            unitPrice = BigDecimal("20.00"),
            finalPrice = BigDecimal("20.00"),
            itemStatus = ItemStatus.PAID,
            vatId = vat19,
            takeAway = false,
        )
        val promotion =
            db.fiscal.promotion(
                name = "20.00 off bill",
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
            billId = bill,
            promotionId = promotion,
            orderItemId = null,
            deductedAmount = BigDecimal("20.00"),
            appliedBy = admin.id,
            appliedAt = now,
        )
        db.fiscal.billVatDetail(
            billId = bill,
            vatId = vat19,
            totalAmount = BigDecimal("3.00"),
            netAmount = BigDecimal("2.52"), // 3.00 / 1.19
            vatAmount = BigDecimal("0.48"),
        )
        db.fiscal.payment(
            billId = bill,
            paymentTypeId = cash.id,
            amount = BigDecimal("3.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        val zip =
            runBlocking {
                service.generateExport(
                    DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"),
                )
            }

        val transactionRows = parseCsv(assertNotNull(readZipEntry(zip, "transactions.csv")))
        val linesVatRows = parseCsv(assertNotNull(readZipEntry(zip, "lines_vat.csv")))
        val transactionsVatRows = parseCsv(assertNotNull(readZipEntry(zip, "transactions_vat.csv")))
        val businessCaseRows = parseCsv(assertNotNull(readZipEntry(zip, "businesscases.csv")))
        assertEquals(1, transactionRows.size, "fixture builds exactly one Beleg")
        val bonId = transactionRows.first()["BON_ID"]!!

        val key1LinesVat =
            linesVatRows
                .filter { it["BON_ID"] == bonId && it["UST_SCHLUESSEL"] == "1" }
                .sumOf { parseAmount(it["POS_BRUTTO"]!!) }
        val key1TxVat =
            transactionsVatRows
                .filter { it["BON_ID"] == bonId && it["UST_SCHLUESSEL"] == "1" }
                .sumOf { parseAmount(it["BON_BRUTTO"]!!) }
        assertEquals(0, key1TxVat.compareTo(BigDecimal("3.00")), "sanity: transactions_vat key 1 carries the 3.00 tip; got $key1TxVat")
        assertEquals(
            0,
            key1LinesVat.compareTo(key1TxVat),
            "Σ lines_vat.POS_BRUTTO key 1 ($key1LinesVat) must equal transactions_vat.BON_BRUTTO ($key1TxVat): " +
                "the owner tip is taxed at the item rate even on a fully discounted bill",
        )
        val key5LinesVat = linesVatRows.filter { it["BON_ID"] == bonId && it["UST_SCHLUESSEL"] == "5" }
        assertEquals(emptyList(), key5LinesVat, "an owner tip must never be exported under key 5 (Nicht steuerbar)")

        val tipCases = businessCaseRows.filter { it["GV_TYP"] == DsfinvkExportDto.BusinessCaseTypes.TRINKGELD_AG }
        assertEquals(listOf("1"), tipCases.map { it["UST_SCHLUESSEL"] }, "TrinkgeldAG business case must be keyed 1; rows=$tipCases")
        assertEquals(0, parseAmount(tipCases.single()["Z_UMS_BRUTTO"]!!).compareTo(BigDecimal("3.00")), "TrinkgeldAG gross 3.00")
    }

    /**
     * Reads a single CSV entry (by exact basename) out of the export ZIP as text, or null.
     */
    private fun readZipEntry(
        zip: ByteArray,
        name: String,
    ): String? {
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name.substringAfterLast('/') == name) return zis.readBytes().decodeToString()
                entry = zis.nextEntry
            }
        }
        return null
    }

    /** Parses a `;`-delimited, `"`-quoted DSFinV-K CSV into a list of header->value maps. */
    private fun parseCsv(csv: String): List<Map<String, String>> {
        val lines = csv.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()
        val header = splitCsvLine(lines.first())
        return lines.drop(1).map { line ->
            val fields = splitCsvLine(line)
            header.indices.associate { i -> header[i] to fields.getOrElse(i) { "" } }
        }
    }

    /** Quote-aware split of a `;`-delimited DSFinV-K CSV row. */
    private fun splitCsvLine(line: String): List<String> {
        val fields = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' -> inQuotes = !inQuotes
                c == ';' && !inQuotes -> {
                    fields.add(current.toString())
                    current.clear()
                }
                else -> current.append(c)
            }
            i++
        }
        fields.add(current.toString())
        return fields
    }

    /** Numeric DSFinV-K fields use a comma decimal separator. */
    private fun parseAmount(value: String): BigDecimal = BigDecimal(value.replace(",", "."))
}
