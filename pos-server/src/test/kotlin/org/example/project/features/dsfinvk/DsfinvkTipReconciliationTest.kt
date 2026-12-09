package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.dsfinvkPeriodOf
import org.example.project.testutils.seed.tableSession
import org.example.project.testutils.seed.zBonRecord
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
import kotlin.test.assertTrue

/**
 * Pins the DSFinV-K tip-reconciliation fix (audit finding H3).
 *
 * Two defects existed:
 * 1. `transactions.csv` `UMS_BRUTTO` was sourced from `bill.billAmount` alone, which EXCLUDES the
 *    tip — but `lines_vat.csv`/`lines.csv` already emit a dedicated tip row (`bill.tips`). So
 *    `Σ(lines_vat.POS_BRUTTO for a BON_ID) != UMS_BRUTTO` whenever a tip existed.
 * 2. `generateBusinessCases` only booked the Trinkgeld GV_TYP aggregate when
 *    `tipAmount > 0 && !isStorno`, so a storno reverse bill (whose `tips` field is already
 *    negated, mirroring `billAmount`/`discountAmount`/`promotionAmount`) was skipped entirely —
 *    leaving the TrinkgeldAN aggregate positive after a full reversal instead of netting to zero.
 *
 * Fix: `UMS_BRUTTO = billAmount + tips` (so the receipt gross includes the VAT-free tip, matching
 * `Σlines_vat`), and `generateBusinessCases` books the tip unconditionally on sign (`tipAmount !=
 * 0`), reusing the already-signed `bill.tips` value so storno reversals net to zero symmetrically
 * with how items/vouchers/promotions are handled.
 */
@Tag("testdb")
@DisplayName("DSFinV-K export — tip reconciliation (H3)")
class DsfinvkTipReconciliationTest {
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
    fun `sale with a tip - lines_vat POS_BRUTTO sums to transactions UMS_BRUTTO`() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val vats = db.seed.defaultVatRates()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val tws = db.seed.tableSession("TIPREC1")
        val category = db.seed.category("Tip Reconciliation Cat")
        val product = db.seed.createProduct(category.id, "Tip Reconciliation Product", "TR001")
        val now = currentTimeStamp()

        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-TIPREC-TEST",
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

        // Sale: 20.00 item + 3.00 tip, no discounts/promotions/vouchers.
        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "TIPREC-A",
                billAmount = BigDecimal("20.00"),
                paidAmount = BigDecimal("23.00"),
                tips = BigDecimal("3.00"),
                tipRecipient = TipRecipient.EMPLOYEE,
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

        db.fiscal.payment(
            billId = bill,
            paymentTypeId = cash.id,
            amount = BigDecimal("23.00"),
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

        val transactionRows = parseCsv(transactionsCsv)
        val linesVatRows = parseCsv(linesVatCsv)
        assertEquals(1, transactionRows.size, "fixture builds exactly one Beleg")

        val bonId = transactionRows.first()["BON_ID"]!!
        val umsBrutto = parseAmount(transactionRows.first()["UMS_BRUTTO"]!!)

        val lineVatRowsForBon = linesVatRows.filter { it["BON_ID"] == bonId }
        assertTrue(lineVatRowsForBon.isNotEmpty(), "expected at least one lines_vat row for BON_ID=$bonId")
        val sumPosBrutto = lineVatRowsForBon.sumOf { parseAmount(it["POS_BRUTTO"]!!) }

        assertTrue(
            umsBrutto.compareTo(BigDecimal("23.00")) == 0,
            "sanity: UMS_BRUTTO must include the 3.00 tip on top of the 20.00 item (=23.00); got $umsBrutto",
        )
        assertEquals(
            0,
            sumPosBrutto.compareTo(umsBrutto),
            "Σ(lines_vat.POS_BRUTTO) for BON_ID=$bonId ($sumPosBrutto) must equal transactions.UMS_BRUTTO ($umsBrutto)",
        )
    }

    @Test
    fun `full storno of a tipped sale nets the TrinkgeldAN businesscases aggregate to zero`() =
        run {
            val admin = db.seed.admin()
            val shop = db.seed.shop()
            val vats = db.seed.defaultVatRates()
            val tws = db.seed.tableSession("TIPREC2")
            val category = db.seed.category("Tip Storno Cat")
            val product = db.seed.createProduct(category.id, "Tip Storno Product", "TS001")
            val now = currentTimeStamp()

            db.fiscal.terminal(
                deviceId = "unknown",
                clientId = "TERM-TIPSTORNO-TEST",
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

            // Original sale: 20.00 item + 5.00 employee tip.
            val originalBill =
                db.fiscal.bill(
                    employeeId = admin.id,
                    tableSessionId = session,
                    billNumber = "TIPSTORNO-ORIG",
                    billAmount = BigDecimal("20.00"),
                    paidAmount = BigDecimal("25.00"),
                    tips = BigDecimal("5.00"),
                    tipRecipient = TipRecipient.EMPLOYEE,
                    startTime = now,
                    endTime = now,
                    zBonId = zBon,
                )
            // Reverse bill: fully negated (mirrors BillServiceImpl.deleteBill's reversal).
            val reverseBill =
                db.fiscal.bill(
                    employeeId = admin.id,
                    tableSessionId = session,
                    billNumber = "TIPSTORNO-REV",
                    billAmount = BigDecimal("-20.00"),
                    paidAmount = BigDecimal("-25.00"),
                    tips = BigDecimal("-5.00"),
                    tipRecipient = TipRecipient.EMPLOYEE,
                    deletedBillId = originalBill,
                    startTime = now,
                    endTime = now,
                    zBonId = zBon,
                )

            db.fiscal.orderItem(
                sessionId = session,
                productId = product.id,
                billId = originalBill,
                unitPrice = BigDecimal("20.00"),
                finalPrice = BigDecimal("20.00"),
                itemStatus = ItemStatus.PAID,
                vatId = vat19,
                takeAway = false,
            )

            val businessCases =
                listOf(db.seed.zBonRecord(zBon)).let { zBons ->
                    service.generateBusinessCases(period = db.seed.dsfinvkPeriodOf(zBons.map { it.id }), zBons = zBons, cashRegisterId = "SN-1")
                }
            val tipAggregateRows = businessCases.filter { it.gvTyp == DsfinvkExportDto.BusinessCaseTypes.TRINKGELD_AN }

            assertTrue(tipAggregateRows.isNotEmpty(), "expected at least one TrinkgeldAN aggregate row; got: $businessCases")

            val netTipBrutto = tipAggregateRows.sumOf { BigDecimal(it.zUmsBrutto) }
            val netTipNetto = tipAggregateRows.sumOf { BigDecimal(it.zUmsNetto) }

            assertEquals(
                0,
                netTipBrutto.compareTo(BigDecimal.ZERO),
                "TrinkgeldAN brutto must net to zero after full storno; got $netTipBrutto from $tipAggregateRows",
            )
            assertEquals(
                0,
                netTipNetto.compareTo(BigDecimal.ZERO),
                "TrinkgeldAN netto must net to zero after full storno; got $netTipNetto from $tipAggregateRows",
            )
        }

    /**
     * H3 acceptance criterion also has to hold when the Bon carries a bill-wide/line-level
     * PROMOTION (promotionAmount > 0). billAmount does NOT include the promotion deduction
     * (BillServiceImpl validates `vatSum == billAmount − promotionAmount`), and lines_vat emits a
     * negative promotion Rabatt row, so UMS_BRUTTO must net the promotion (billAmount −
     * promotionAmount + tips) to equal Σlines_vat.
     */
    @Test
    fun `sale with a promotion and a tip - lines_vat POS_BRUTTO sums to transactions UMS_BRUTTO`() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val vats = db.seed.defaultVatRates()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val tws = db.seed.tableSession("TIPREC3")
        val category = db.seed.category("Tip Promo Cat")
        val product = db.seed.createProduct(category.id, "Tip Promo Product", "TP001")
        val now = currentTimeStamp()

        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-TIPPROMO-TEST",
            registeredAt = now,
            lastSeenAt = now,
        )

        val zBon = newZBon(shop, admin, now)
        val session = tws.sessionId
        val vat19 = vats[0]

        // Sale: 20.00 item, ITEM_SPECIFIC promotion deducting 4.00, 3.00 tip.
        // Paid total = billAmount(20) − promotionAmount(4) + tips(3) = 19.00.
        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "TIPPROMO-A",
                billAmount = BigDecimal("20.00"),
                promotionAmount = BigDecimal("4.00"),
                paidAmount = BigDecimal("19.00"),
                tips = BigDecimal("3.00"),
                tipRecipient = TipRecipient.EMPLOYEE,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )

        val item =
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
                name = "4 EUR off",
                description = null,
                discountType = DiscountType.FIXED_AMOUNT,
                discountValue = BigDecimal("4.00"),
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
            orderItemId = item,
            deductedAmount = BigDecimal("4.00"),
            appliedBy = admin.id,
            appliedAt = now,
        )

        db.fiscal.payment(
            billId = bill,
            paymentTypeId = cash.id,
            amount = BigDecimal("19.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        assertReconciles("promotion+tip")
    }

    /**
     * Pins the H3b fix: `generateLineVats` previously emitted the item row at the DISCOUNTED
     * `finalPrice` AND a negative discount Rabatt row of `−(unitPrice − finalPrice)`, so a
     * discounted line was understated by `discountAmount` (double-subtraction). Fixed by mirroring
     * `generateLineItems` (lines.csv): the item row now carries the UNDISCOUNTED `unitPrice` when
     * `item.discount < 1`, so `item(unitPrice) + rabatt(-discount) = finalPrice`.
     *
     * Also verifies the full three-way per-BON_ID reconciliation:
     * `Σlines_vat.POS_BRUTTO == transactions.UMS_BRUTTO == Σtransactions_vat.BON_BRUTTO`, and that
     * lines.csv and lines_vat.csv now agree on the discounted line's (undiscounted) item-row gross.
     */
    @Test
    fun `sale with a line discount and a tip - lines_vat POS_BRUTTO sums to transactions UMS_BRUTTO`() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val vats = db.seed.defaultVatRates()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val tws = db.seed.tableSession("TIPREC4")
        val category = db.seed.category("Tip Discount Cat")
        val product = db.seed.createProduct(category.id, "Tip Discount Product", "TD001")
        val now = currentTimeStamp()

        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-TIPDISCOUNT-TEST",
            registeredAt = now,
            lastSeenAt = now,
        )

        val zBon = newZBon(shop, admin, now)
        val session = tws.sessionId
        val vat19 = vats[0]

        // Sale: item list price 20.00 discounted to 18.00 (10% off), plus a 3.00 tip.
        // billAmount = Σ finalPrice = 18.00; paid = 18 + 3 = 21.00.
        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "TIPDISCOUNT-A",
                billAmount = BigDecimal("18.00"),
                paidAmount = BigDecimal("21.00"),
                tips = BigDecimal("3.00"),
                tipRecipient = TipRecipient.EMPLOYEE,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )

        db.fiscal.orderItem(
            sessionId = session,
            productId = product.id,
            billId = bill,
            unitPrice = BigDecimal("20.00"),
            finalPrice = BigDecimal("18.00"),
            discount = BigDecimal("0.90"),
            itemStatus = ItemStatus.PAID,
            vatId = vat19,
            takeAway = false,
        )

        db.fiscal.payment(
            billId = bill,
            paymentTypeId = cash.id,
            amount = BigDecimal("21.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        assertReconciles("discount+tip")
    }

    /**
     * Full three-way reconciliation for a discounted line, with NO tip. Tip is deliberately
     * omitted here: for a non-ADMIN employee tip, `BillServiceImpl.createBillVat` intentionally
     * excludes the tip from `BillVatDetail` (tips paid to an employee aren't taxable POS revenue),
     * so `Σtransactions_vat.BON_BRUTTO` would legitimately differ from `UMS_BRUTTO` in that case —
     * a separate, correct behavior that would conflate this assertion. Removing the tip isolates
     * the H3b fix and lets all three surfaces reconcile exactly.
     *
     * Confirms: `Σlines_vat.POS_BRUTTO == transactions.UMS_BRUTTO == Σtransactions_vat.BON_BRUTTO`,
     * and that lines.csv's item row and lines_vat.csv's item row now carry the SAME (undiscounted)
     * gross for the discounted line (previously lines_vat's item row was at the discounted
     * finalPrice, disagreeing with lines.csv's undiscounted unitPrice).
     */
    @Test
    fun `sale with a line discount - lines, lines_vat, and transactions_vat fully reconcile`() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val vats = db.seed.defaultVatRates()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val tws = db.seed.tableSession("TIPREC5")
        val category = db.seed.category("Discount ThreeWay Cat")
        val product = db.seed.createProduct(category.id, "Discount ThreeWay Product", "TW001")
        val now = currentTimeStamp()

        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-TIPREC5-TEST",
            registeredAt = now,
            lastSeenAt = now,
        )

        val zBon = newZBon(shop, admin, now)
        val session = tws.sessionId
        val vat19 = vats[0]

        // Sale: item list price 20.00 discounted to 18.00 (10% off), NO tip.
        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "TIPREC5-A",
                billAmount = BigDecimal("18.00"),
                paidAmount = BigDecimal("18.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )

        db.fiscal.billVatDetail(
            billId = bill,
            vatId = vat19,
            netAmount = BigDecimal("15.13"),
            vatAmount = BigDecimal("2.87"),
            totalAmount = BigDecimal("18.00"),
        )

        db.fiscal.orderItem(
            sessionId = session,
            productId = product.id,
            billId = bill,
            unitPrice = BigDecimal("20.00"),
            finalPrice = BigDecimal("18.00"),
            discount = BigDecimal("0.90"),
            itemStatus = ItemStatus.PAID,
            vatId = vat19,
            takeAway = false,
        )

        db.fiscal.payment(
            billId = bill,
            paymentTypeId = cash.id,
            amount = BigDecimal("18.00"),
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
        val linesCsv = readZipEntry(zip, "lines.csv")
        assertNotNull(linesCsv, "lines.csv must be present in the export ZIP")
        val linesVatCsv = readZipEntry(zip, "lines_vat.csv")
        assertNotNull(linesVatCsv, "lines_vat.csv must be present in the export ZIP")
        val transactionsVatCsv = readZipEntry(zip, "transactions_vat.csv")
        assertNotNull(transactionsVatCsv, "transactions_vat.csv must be present in the export ZIP")

        val transactionRows = parseCsv(transactionsCsv)
        val linesRows = parseCsv(linesCsv)
        val linesVatRows = parseCsv(linesVatCsv)
        val transactionsVatRows = parseCsv(transactionsVatCsv)
        assertEquals(1, transactionRows.size, "fixture builds exactly one Beleg")

        val bonId = transactionRows.first()["BON_ID"]!!
        val umsBrutto = parseAmount(transactionRows.first()["UMS_BRUTTO"]!!)

        assertTrue(
            umsBrutto.compareTo(BigDecimal("18.00")) == 0,
            "sanity: no tip/promotion, so UMS_BRUTTO must equal the discounted finalPrice (18.00); got $umsBrutto",
        )

        val lineVatRowsForBon = linesVatRows.filter { it["BON_ID"] == bonId }
        assertTrue(lineVatRowsForBon.isNotEmpty(), "expected lines_vat rows for BON_ID=$bonId")
        val sumPosBrutto = lineVatRowsForBon.sumOf { parseAmount(it["POS_BRUTTO"]!!) }

        val transactionsVatRowsForBon = transactionsVatRows.filter { it["BON_ID"] == bonId }
        assertTrue(transactionsVatRowsForBon.isNotEmpty(), "expected transactions_vat rows for BON_ID=$bonId")
        val sumBonBrutto = transactionsVatRowsForBon.sumOf { parseAmount(it["BON_BRUTTO"]!!) }

        // Full three-way reconciliation, per BON_ID.
        assertEquals(
            0,
            sumPosBrutto.compareTo(umsBrutto),
            "Σ(lines_vat.POS_BRUTTO) for BON_ID=$bonId ($sumPosBrutto) must equal transactions.UMS_BRUTTO ($umsBrutto)",
        )
        assertEquals(
            0,
            sumBonBrutto.compareTo(umsBrutto),
            "Σ(transactions_vat.BON_BRUTTO) for BON_ID=$bonId ($sumBonBrutto) must equal transactions.UMS_BRUTTO ($umsBrutto)",
        )

        // lines.csv and lines_vat.csv must agree on the item row's gross for the discounted line —
        // both keyed by the shared POS_ZEILE="1" (the item row; POS_ZEILE="2" is the Rabatt row on
        // both surfaces).
        val lineItemRow = linesRows.first { it["BON_ID"] == bonId && it["POS_ZEILE"] == "1" }
        val lineVatItemRow = lineVatRowsForBon.first { it["POS_ZEILE"] == "1" }
        val lineItemGross = parseAmount(lineItemRow["STK_BR"]!!)
        val lineVatItemGross = parseAmount(lineVatItemRow["POS_BRUTTO"]!!)

        assertEquals(
            0,
            lineItemGross.compareTo(BigDecimal("20.00")),
            "lines.csv item row must carry the UNDISCOUNTED unitPrice (20.00); got $lineItemGross",
        )
        assertEquals(
            0,
            lineVatItemGross.compareTo(lineItemGross),
            "lines.csv item row ($lineItemGross) and lines_vat.csv item row ($lineVatItemGross) must " +
                "agree on the discounted line's gross after the H3b fix",
        )
    }

    /**
     * Runs a full export and asserts Σ(lines_vat.POS_BRUTTO for the single Beleg) == its
     * transactions.UMS_BRUTTO. The fixtures above each build exactly one Beleg.
     */
    private fun assertReconciles(label: String) {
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

        val transactionRows = parseCsv(transactionsCsv)
        val linesVatRows = parseCsv(linesVatCsv)
        assertEquals(1, transactionRows.size, "[$label] fixture builds exactly one Beleg")

        val bonId = transactionRows.first()["BON_ID"]!!
        val umsBrutto = parseAmount(transactionRows.first()["UMS_BRUTTO"]!!)

        val lineVatRowsForBon = linesVatRows.filter { it["BON_ID"] == bonId }
        assertTrue(lineVatRowsForBon.isNotEmpty(), "[$label] expected lines_vat rows for BON_ID=$bonId")
        val sumPosBrutto = lineVatRowsForBon.sumOf { parseAmount(it["POS_BRUTTO"]!!) }

        assertEquals(
            0,
            sumPosBrutto.compareTo(umsBrutto),
            "[$label] Σ(lines_vat.POS_BRUTTO) for BON_ID=$bonId ($sumPosBrutto) must equal " +
                "transactions.UMS_BRUTTO ($umsBrutto); diff=${sumPosBrutto - umsBrutto}",
        )
    }

    private fun newZBon(
        shop: ShopInfoRecord,
        admin: EmployeeRecord,
        now: kotlinx.datetime.LocalDateTime,
    ): Long =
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

    /**
     * Reads a single CSV entry (by exact filename) out of the export ZIP as text, or null.
     *
     * Matches on the exact basename (not a bare `endsWith` on the full entry name) — several
     * DSFinV-K filenames share a suffix (e.g. "datapayment.csv" ends with "payment.csv"), so a
     * naive suffix match can silently return the wrong file's content.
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
