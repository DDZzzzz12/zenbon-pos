package org.example.project.features.bill

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.promotion.PromotionDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.bill.mapper.forSale
import org.example.project.features.bill.mapper.forStorno
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.sales.billRepositories
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.promotion
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.NonTaxableTipCarrier
import org.example.project.utils.builder.KassenbelegInput
import org.example.project.utils.builder.ProcessDataBuilder
import org.example.project.utils.toBigDecimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * E2E-2026-09-15 N1: an EMPLOYEE tip (TrinkgeldAN) is **non-taxable and not turnover**, so it must
 * not be modelled as a 0 % [org.example.project.features.bill.domain.models.BillVatDetail] row.
 * Such a row balanced the signed Beleg, but then leaked downstream into the Z-Bon VAT groups, a
 * "TE0%" Kassenbuch line, receipts and revenue figures.
 *
 * The tip now reaches the signature through `ProcessDataBuilder`'s explicit `nonTaxableExtra`
 * instead, which lands in the same 5th ("nicht steuerbar") brutto slot — so **the signed bytes do
 * not change at all**. The pair of assertions in
 * `employee tip - signed ProcessData is unchanged - tip still in the 0pct slot` is what pins that
 * claim; [BillSigningBalanceTest] pins the same payload from the other side.
 *
 * Each interaction case below is a path where the new invariant
 * (`Σ vatDetails == paidAmount − non-taxable tip`) could break.
 */
@Tag("testdb")
@DisplayName("Employee tip is not a VAT row (E2E-2026-09-15 N1)")
class BillTipNotAVatRowTest {
    private val deviceId = "tip-not-a-vat-row-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private data class ParsedProcessData(
        val vatSlots: List<BigDecimal>,
        val paymentTotal: BigDecimal,
        val raw: String,
    ) {
        val vatTotal: BigDecimal get() = vatSlots.fold(BigDecimal.ZERO) { acc, v -> acc + v }
    }

    /** Parses `BonType^b19_b7_b105_b55_b0^amount:Bar_...` into its brutto slots and payment total. */
    private fun parse(processData: String): ParsedProcessData {
        val parts = processData.split("^")
        val vatSlots = parts[1].split("_").map { BigDecimal(it) }
        val paymentTotal =
            parts[2]
                .split("_")
                .filter { it.isNotEmpty() }
                .fold(BigDecimal.ZERO) { acc, tender -> acc + BigDecimal(tender.substringBefore(":")) }
        return ParsedProcessData(vatSlots, paymentTotal, processData)
    }

    private lateinit var db: TestDbScope

    /**
     * Rebuilds the signed Kassenbeleg-V1 payload for [billId] and parses it, from the stored records: production's
     * `KassenbelegInput.forSale` build for a forward sale, and `KassenbelegInput.forStorno` (reversed VAT rows + the
     * refund payments + [NonTaxableTipCarrier]) for a reverse bill.
     *
     * On TestDb (step 5 S4e) the forward leg is production's own record build; on H2 it was the entity twin
     * `entitySaleKassenbeleg`, held equal to it by `BillKassenbelegParityTest`. The storno leg calls the same record
     * input the Storno call site builds, but still reassembles its arguments rather than invoking the call site, so it is
     * NOT a gate on that call site. A real gate would have to read the `processData` persisted to the signing queue,
     * which `deleteBill` writes only when a sign attempt FAILS under `TseFailureBehavior.QUEUE` (see
     * TseSigningOutcomeResolver), which does not occur under the simulated TSE.
     */
    private fun parseProcessData(billId: Long): ParsedProcessData {
        val repositories = db.seed.billRepositories()
        val processData =
            db.seed.read {
                val bill = repositories.bills.findRecord(billId)!!
                val originalId = bill.deletedBillId
                if (originalId == null) {
                    ProcessDataBuilder.buildKassenbeleg(
                        KassenbelegInput.forSale(
                            bill = bill,
                            vat = repositories.vatDetails.byBill(billId),
                            payments = repositories.payments.byBill(billId),
                        ),
                    )
                } else {
                    ProcessDataBuilder.buildKassenbeleg(
                        KassenbelegInput.forStorno(
                            original = repositories.bills.findRecord(originalId)!!,
                            originalVatTotals = repositories.vatDetails.byBill(originalId).map { it.totalAmount.toBigDecimal() },
                            reverseVat = repositories.vatDetails.byBill(billId),
                            refunded = repositories.payments.refundsOf(listOf(billId)).getValue(billId),
                        ),
                    )
                }
            }
        return parse(processData)
    }

    /** Bill [billId]'s VAT rows as (rate, total), by row id. */
    private fun vatRows(billId: Long): List<Pair<BigDecimal, BigDecimal>> =
        db.sql
            .rows(
                "SELECT v.vat_rate, d.total_amount FROM bill_vat_detail d JOIN vat v ON v.id = d.vat_id WHERE d.bill_id = ? ORDER BY d.id",
                billId,
            ).map { (it.decimal("vat_rate")) to (it.decimal("total_amount")) }

    private fun vatSum(billId: Long): BigDecimal = vatRows(billId).fold(BigDecimal.ZERO) { acc, row -> acc + row.second }

    /** Bill [billId]'s `(paid_amount, tips)`. */
    private fun paidAndTips(billId: Long): Pair<BigDecimal, BigDecimal> {
        val row = db.sql.rows("SELECT paid_amount, tips FROM bill WHERE id = ?", billId).single()
        return (row.decimal("paid_amount")) to (row.decimal("tips"))
    }

    /** [NonTaxableTipCarrier] over bill [billId]'s records, as the signer calls it. */
    private fun carrierOutsideVatDetails(billId: Long): BigDecimal {
        val repositories = db.seed.billRepositories()
        return db.seed.read {
            val bill = repositories.bills.findRecord(billId)!!
            NonTaxableTipCarrier.outsideVatDetails(
                tipRecipient = bill.tipRecipient,
                tips = bill.tips.toBigDecimal(),
                paidAmount = bill.paidAmount.toBigDecimal(),
                vatTotals = repositories.vatDetails.byBill(billId).map { it.totalAmount.toBigDecimal() },
            )
        }
    }

    private fun createTerminal() = db.seed.terminal(deviceId, "TERM-TIP-NOT-VAT")

    /** The 0 %/key-5 "Nicht steuerbar" rate the pre-fix tip row used — seeded so its absence is a real finding. */
    private fun ensureZeroRateVat(): String = db.seed.vat("C", "Zero", "0.0000")

    /** `BillRepositoryImpl` derives TrinkgeldAN for every non-ADMIN closer and TrinkgeldAG for an ADMIN. */
    private fun closerFor(
        recipient: TipRecipient,
        suffix: String,
    ): EmployeeRecord =
        if (recipient == TipRecipient.OWNER) {
            db.seed.admin(employeeNumber = "TNV_A_$suffix", username = "tnv_a_$suffix")
        } else {
            db.seed.manager(employeeNumber = "TNV_M_$suffix", username = "tnv_m_$suffix")
        }

    /**
     * A table whose session the closer owns (works for ADMIN too — isManager() is MANAGER-only, so we cannot rely on
     * it for the OWNER case), with one OPEN line of [productId] at [price]. Returns (session id, line id).
     */
    private fun seedOpenItem(
        tableNumber: String,
        closer: EmployeeRecord,
        productId: Long,
        vatId: String,
        price: BigDecimal,
    ): Pair<Long, Long> {
        val tws = db.seed.tableWithSession(tableNumber, owner = closer.id)
        return tws.sessionId to db.seed.orderLine(tws.sessionId, productId, vatId, price.toPlainString())
    }

    private fun billService(): BillService = GlobalContext.get().get<BillService>()

    private fun createBill(
        closer: EmployeeRecord,
        request: BillDto.CreateBillRequestDto,
    ): Long = runBlocking { billService().createBill(employeeId = closer.id.toString(), deviceId = deviceId, request = request) }.billId

    /**
     * Seeds a one-item (20.00 @ 19 %) session and closes it through the real service with [tip],
     * paid in full by cash. Returns the created bill id.
     */
    private fun closeBillWithTip(
        tip: BigDecimal,
        recipient: TipRecipient,
        suffix: String,
    ): Long {
        val seed = db.seed
        val vat19 = seed.defaultVatRates().first()
        ensureZeroRateVat()
        val closer = closerFor(recipient, suffix)
        val cash = seed.paymentType("Cash_$suffix", isCash = true)
        val category = seed.category("Tip NV Cat $suffix")
        val product = seed.product(category.id, "Tip NV Product $suffix", "TNV_$suffix", "20.0000")
        createTerminal()
        val (sessionId, itemId) = seedOpenItem("TIPNV_$suffix", closer, product.id, vat19, BigDecimal("20.00"))

        return createBill(
            closer,
            BillDto.CreateBillRequestDto(
                tableSessionId = sessionId,
                orderItems = listOf(itemId),
                billAmount = "20.00",
                tips = tip.toPlainString(),
                payments =
                    listOf(
                        PaymentDto.PaymentRequest(amount = (BigDecimal("20.00") + tip).toPlainString(), paymentTypeId = cash.id),
                    ),
            ),
        )
    }

    /** One [item] @19 %, a BILL_WIDE FIXED_AMOUNT [promotion], an EMPLOYEE [tip], the rest in cash. */
    private fun closeBillWithPromotionAndTip(
        item: BigDecimal,
        promotion: BigDecimal,
        tip: BigDecimal,
    ): Long {
        val seed = db.seed
        val vat19 = seed.defaultVatRates().first()
        ensureZeroRateVat()
        val closer = closerFor(TipRecipient.EMPLOYEE, "PRO")
        val cash = seed.paymentType("Cash_PRO", isCash = true)
        val category = seed.category("Tip NV Cat PRO")
        val product = seed.product(category.id, "Tip NV Product PRO", "TNV_PRO", item.toPlainString())
        createTerminal()
        val (sessionId, itemId) = seedOpenItem("TIPNV_PRO", closer, product.id, vat19, item)
        val promotionId =
            seed.promotion(
                name = "${promotion.toPlainString()} off bill",
                discountType = DiscountType.FIXED_AMOUNT,
                discountValue = promotion.toPlainString(),
                scope = PromotionScope.BILL_WIDE,
                createdBy = closer.id,
            )

        return createBill(
            closer,
            BillDto.CreateBillRequestDto(
                tableSessionId = sessionId,
                orderItems = listOf(itemId),
                billAmount = item.toPlainString(),
                tips = tip.toPlainString(),
                payments =
                    listOf(
                        PaymentDto.PaymentRequest(amount = (item - promotion + tip).toPlainString(), paymentTypeId = cash.id),
                    ),
                promotions = listOf(PromotionDto.PromotionApplyRequestDto(promotionId = promotionId, orderItemId = null)),
            ),
        )
    }

    /** One [item] @19 %, part-paid by a [voucher] Mehrzweckgutschein tender, an EMPLOYEE [tip], rest cash. */
    private fun closeBillWithVoucherAndTip(
        item: BigDecimal,
        voucher: BigDecimal,
        tip: BigDecimal,
    ): Long {
        val seed = db.seed
        val vat19 = seed.defaultVatRates().first()
        ensureZeroRateVat()
        val closer = closerFor(TipRecipient.EMPLOYEE, "VOU")
        val cash = seed.paymentType("Cash_VOU", isCash = true)
        val voucherTender = seed.paymentType("Voucher_VOU", isCash = false, isVoucher = true)
        val category = seed.category("Tip NV Cat VOU")
        val product = seed.product(category.id, "Tip NV Product VOU", "TNV_VOU", item.toPlainString())
        createTerminal()
        val (sessionId, itemId) = seedOpenItem("TIPNV_VOU", closer, product.id, vat19, item)

        return createBill(
            closer,
            BillDto.CreateBillRequestDto(
                tableSessionId = sessionId,
                orderItems = listOf(itemId),
                billAmount = item.toPlainString(),
                tips = tip.toPlainString(),
                payments =
                    listOf(
                        PaymentDto.PaymentRequest(amount = voucher.toPlainString(), paymentTypeId = voucherTender.id),
                        PaymentDto.PaymentRequest(amount = (item - voucher + tip).toPlainString(), paymentTypeId = cash.id),
                    ),
                // EXTERNAL source: no internal Voucher row lookup, so the fixture stays
                // focused on the tender's effect on the non-taxable bucket.
                voucherRedeem =
                    listOf(
                        VoucherDto.RedeemVoucherRequestDto(
                            voucherNumber = "EXT-TNV-1",
                            redeemedAmount = voucher.toPlainString(),
                            voucherSource = VoucherSourceType.EXTERNAL,
                        ),
                    ),
            ),
        )
    }

    /** One [item] at the 0 % rate plus an EMPLOYEE [tip] — item row and tip share the same slot. */
    private fun closeZeroRatedBillWithTip(
        item: BigDecimal,
        tip: BigDecimal,
    ): Long {
        val seed = db.seed
        seed.defaultVatRates()
        val vat0 = ensureZeroRateVat()
        val closer = closerFor(TipRecipient.EMPLOYEE, "ZER")
        val cash = seed.paymentType("Cash_ZER", isCash = true)
        val category = seed.category("Tip NV Cat ZER")
        val product = seed.product(category.id, "Tip NV Product ZER", "TNV_ZER", item.toPlainString())
        createTerminal()
        val (sessionId, itemId) = seedOpenItem("TIPNV_ZER", closer, product.id, vat0, item)

        return createBill(
            closer,
            BillDto.CreateBillRequestDto(
                tableSessionId = sessionId,
                orderItems = listOf(itemId),
                billAmount = item.toPlainString(),
                tips = tip.toPlainString(),
                payments = listOf(PaymentDto.PaymentRequest(amount = (item + tip).toPlainString(), paymentTypeId = cash.id)),
            ),
        )
    }

    /** Stornos [billId] through the real service (by its own closer) and returns the reverse bill id. */
    private fun stornoOf(billId: Long): Long {
        val closerId = db.sql.string("SELECT employee_id FROM bill WHERE id = ?", billId)!!
        runBlocking {
            billService().deleteBill(
                employeeId = closerId,
                deviceId = deviceId,
                billId = billId.toString(),
                deletingReason = "tip storno test",
            )
        }
        return db.sql.long("SELECT id FROM bill WHERE deleted_bill_id = ?", billId)
    }

    /**
     * Rewrites [billId] into the shape a bill closed BEFORE this change had: the employee tip stored
     * as a 0 % `bill_vat_detail` row, so `Σ vatDetails == paidAmount`. `TsePendingSweeper` re-derives
     * exactly such a bill when it is stranded PENDING across a deploy. No repository writes that shape any more, so it
     * is a row-builder insert (step 5 S4e).
     */
    private fun addLegacyZeroRateTipRow(billId: Long) {
        val tips = paidAndTips(billId).second
        db.seed.rows.insert(
            "bill_vat_detail",
            "bill_id" to billId,
            "vat_id" to ensureZeroRateVat(),
            "total_amount" to tips,
            "net_amount" to tips,
            "vat_amount" to BigDecimal.ZERO,
        )
    }

    @Test
    fun `employee tip - no zero-rate BillVatDetail row is written`() {
        var billId = 0L
        testDbApp(
            setupData = { scope ->
                db = scope
                // 20.00 item @19%, 3.00 employee tip, 23.00 cash
                billId = closeBillWithTip(tip = BigDecimal("3.00"), recipient = TipRecipient.EMPLOYEE, suffix = "NZR")
            },
        ) { _, _ ->
            val rows = vatRows(billId)
            assertTrue(
                rows.none { it.first.compareTo(BigDecimal.ZERO) == 0 },
                "employee tip must not be represented as a 0% VAT row; got $rows",
            )
            assertEquals(0, vatSum(billId).compareTo(BigDecimal("20.00")), "vatDetails must sum to the taxable turnover only")
        }
    }

    @Test
    fun `employee tip - signed ProcessData is unchanged - tip still in the 0pct slot`() {
        var billId = 0L
        testDbApp(
            setupData = { scope ->
                db = scope
                billId = closeBillWithTip(tip = BigDecimal("3.00"), recipient = TipRecipient.EMPLOYEE, suffix = "SIG")
            },
        ) { _, _ ->
            val parsed = parseProcessData(billId)
            assertEquals("20.00", parsed.vatSlots[0].toPlainString(), "19% slot")
            assertEquals("3.00", parsed.vatSlots[4].toPlainString(), "non-taxable slot carries the tip")
            assertEquals(0, parsed.vatTotal.compareTo(parsed.paymentTotal), "Σ Umsatz must equal Σ Zahlung: ${parsed.raw}")
        }
    }

    /**
     * Pins the COUPLING between [NonTaxableTipCarrier] and `BillServiceImpl.writeSale`'s
     * "8. Validate VAT calculation" block (BillServiceImpl.kt:1892-1905).
     *
     * The carrier tells a post-change bill from a pre-upgrade one purely by whether
     * `Σ vatDetails == paidAmount`. That is only a discriminator because bill creation REJECTS any
     * bill whose rows do not sum to `paidAmount − non-taxable tip`. Relax that validation, or add a
     * bill-creation path that skips it, and the carrier silently mis-classifies — signing a wrong
     * payload into WORM, where an imbalance is only ever a warning, never an error.
     */
    @Test
    fun `employee tip via the service - vatDetails never equal paidAmount - pins the carrier's discriminator`() {
        var billId = 0L
        testDbApp(
            setupData = { scope ->
                db = scope
                billId = closeBillWithTip(tip = BigDecimal("3.00"), recipient = TipRecipient.EMPLOYEE, suffix = "CPL")
            },
        ) { _, _ ->
            val vatSum = vatSum(billId)
            val (paidAmount, tips) = paidAndTips(billId)
            assertTrue(
                vatSum.compareTo(paidAmount) != 0,
                "Σ vatDetails ($vatSum) must NEVER equal paidAmount ($paidAmount) on a bill closed " +
                    "through the service with a non-zero employee tip — NonTaxableTipCarrier reads that " +
                    "equality as 'pre-upgrade, the tip is already a row' and would drop the tip from the " +
                    "signed payload",
            )
            assertEquals(
                0,
                vatSum.compareTo(paidAmount - tips),
                "the invariant writeSale enforces: Σ vatDetails == paidAmount − non-taxable tip",
            )
            assertEquals(
                0,
                carrierOutsideVatDetails(billId).compareTo(tips),
                "with that invariant holding, the carrier must classify the bill as post-change and carry the whole tip",
            )
        }
    }

    // --- Interaction cases: each one is a path where the new invariant could break ---

    @Test
    fun `bill-wide promotion plus employee tip - vatDetails sum to billAmount minus promotion`() {
        var billId = 0L
        testDbApp(
            setupData = { scope ->
                db = scope
                // 20.00 @19%, 5.00 bill-wide promotion, 3.00 employee tip, 18.00 cash.
                billId =
                    closeBillWithPromotionAndTip(
                        item = BigDecimal("20.00"),
                        promotion = BigDecimal("5.00"),
                        tip = BigDecimal("3.00"),
                    )
            },
        ) { _, _ ->
            assertEquals(0, vatSum(billId).compareTo(BigDecimal("15.00")), "post-promotion turnover only")
            val parsed = parseProcessData(billId)
            assertEquals("15.00", parsed.vatSlots[0].toPlainString())
            assertEquals("3.00", parsed.vatSlots[4].toPlainString())
            assertEquals(0, parsed.vatTotal.compareTo(parsed.paymentTotal), parsed.raw)
        }
    }

    @Test
    fun `voucher redemption plus employee tip - both share the non-taxable slot`() {
        var billId = 0L
        testDbApp(
            setupData = { scope ->
                db = scope
                // 20.00 @19%, 10.00 Mehrzweckgutschein, 3.00 employee tip, 13.00 cash.
                billId =
                    closeBillWithVoucherAndTip(
                        item = BigDecimal("20.00"),
                        voucher = BigDecimal("10.00"),
                        tip = BigDecimal("3.00"),
                    )
            },
        ) { _, _ ->
            val parsed = parseProcessData(billId)
            assertEquals("20.00", parsed.vatSlots[0].toPlainString(), "19% slot unchanged")
            assertEquals(
                "-7.00",
                parsed.vatSlots[4].toPlainString(),
                "tip (+3.00) and voucher (-10.00) net in the same bucket: ${parsed.raw}",
            )
            assertEquals(0, parsed.vatTotal.compareTo(parsed.paymentTotal), parsed.raw)
        }
    }

    @Test
    fun `zero-rated item plus employee tip - one VAT row, tip added on top of the same slot`() {
        var billId = 0L
        testDbApp(
            setupData = { scope ->
                db = scope
                // 5.00 @0% item, 3.00 employee tip, 8.00 cash.
                billId = closeZeroRatedBillWithTip(item = BigDecimal("5.00"), tip = BigDecimal("3.00"))
            },
        ) { _, _ ->
            assertEquals(1, vatRows(billId).size, "only the item's own 0% row remains")
            val parsed = parseProcessData(billId)
            assertEquals("8.00", parsed.vatSlots[4].toPlainString(), "item + tip in the non-taxable slot")
            assertEquals(0, parsed.vatTotal.compareTo(parsed.paymentTotal), parsed.raw)
        }
    }

    @Test
    fun `pre-upgrade bill whose tip is still a 0pct row - the tip is not counted twice`() {
        var billId = 0L
        testDbApp(
            setupData = { scope ->
                db = scope
                billId = closeBillWithTip(tip = BigDecimal("3.00"), recipient = TipRecipient.EMPLOYEE, suffix = "LEG")
                addLegacyZeroRateTipRow(billId)
            },
        ) { _, _ ->
            // Prove the fixture really produced the legacy shape: an ineffective fixture would
            // leave a post-change bill, and the assertions below would then pass vacuously.
            assertEquals(2, vatRows(billId).size, "legacy shape: the 19% row plus the 0% tip row")
            assertEquals(
                0,
                vatSum(billId).compareTo(paidAndTips(billId).first),
                "legacy shape: Σ vatDetails == paidAmount is exactly the discriminator the carrier keys on",
            )
            val parsed = parseProcessData(billId)
            assertEquals(
                "3.00",
                parsed.vatSlots[4].toPlainString(),
                "a bill closed before the change already carries its tip as a 0% row, so re-deriving " +
                    "must NOT add it again — 6.00 here would be signed against 23.00 of tender: ${parsed.raw}",
            )
            assertEquals(0, parsed.vatTotal.compareTo(parsed.paymentTotal), "Σ Umsatz must equal Σ Zahlung: ${parsed.raw}")
        }
    }

    /**
     * The one configuration where the carrier's "cannot be confused with a genuine 0 %-rated item"
     * claim is load-bearing: a PRE-UPGRADE bill that also sold a real 0 %-rated item, so a 0 % item
     * row and a legacy 0 % tip row sit side by side and nothing distinguishes them by rate. The
     * discriminator is the SUM, not the presence of a 0 % row, so it must still return ZERO.
     */
    @Test
    fun `pre-upgrade bill with a 0pct item and a 0pct tip row - the tip is still not counted twice`() {
        var billId = 0L
        testDbApp(
            setupData = { scope ->
                db = scope
                // 5.00 @0% item, 3.00 employee tip, 8.00 cash — then rewritten to the legacy shape.
                billId = closeZeroRatedBillWithTip(item = BigDecimal("5.00"), tip = BigDecimal("3.00"))
                addLegacyZeroRateTipRow(billId)
            },
        ) { _, _ ->
            // Fixture shape first, as in the other pre-upgrade case: without it the assertions
            // below would pass vacuously on a post-change bill.
            val rows = vatRows(billId)
            assertEquals(2, rows.size, "legacy shape: the 0% item row plus the 0% tip row")
            assertTrue(
                rows.all { it.first.compareTo(BigDecimal.ZERO) == 0 },
                "both rows are 0%-rated, so no rate-based test could tell the item row from the tip row",
            )
            assertEquals(
                0,
                vatSum(billId).compareTo(paidAndTips(billId).first),
                "legacy shape: Σ vatDetails == paidAmount is exactly the discriminator the carrier keys on",
            )
            assertEquals(
                0,
                carrierOutsideVatDetails(billId).compareTo(BigDecimal.ZERO),
                "a genuine 0%-rated item must not stop the carrier recognising the pre-upgrade shape",
            )
            val parsed = parseProcessData(billId)
            assertEquals(
                "8.00",
                parsed.vatSlots[4].toPlainString(),
                "the 0% item (5.00) plus the stored legacy tip row (3.00); adding the tip again would sign " +
                    "11.00 against 8.00 of tender: ${parsed.raw}",
            )
            assertEquals(0, parsed.vatTotal.compareTo(parsed.paymentTotal), "Σ Umsatz must equal Σ Zahlung: ${parsed.raw}")
        }
    }

    @Test
    fun `storno of a pre-upgrade tipped bill - the tip is reversed exactly once`() {
        var reversalId = 0L
        testDbApp(
            setupData = { scope ->
                db = scope
                val originalId = closeBillWithTip(tip = BigDecimal("3.00"), recipient = TipRecipient.EMPLOYEE, suffix = "LGS")
                addLegacyZeroRateTipRow(originalId)
                reversalId = stornoOf(originalId)
            },
        ) { _, _ ->
            val parsed = parseProcessData(reversalId)
            assertEquals("-20.00", parsed.vatSlots[0].toPlainString(), "19% slot negated")
            assertEquals(
                "-3.00",
                parsed.vatSlots[4].toPlainString(),
                "the copied 0% row already reverses the tip; adding the negated tip on top would " +
                    "sign -6.00: ${parsed.raw}",
            )
            assertEquals(
                0,
                parsed.vatTotal.compareTo(parsed.paymentTotal),
                "a double-counted tip unbalances the reversed Beleg: ${parsed.raw}",
            )
        }
    }

    @Test
    fun `storno of a tipped bill - the reversed Beleg still balances`() {
        var reversalId = 0L
        testDbApp(
            setupData = { scope ->
                db = scope
                val originalId = closeBillWithTip(tip = BigDecimal("3.00"), recipient = TipRecipient.EMPLOYEE, suffix = "STO")
                reversalId = stornoOf(originalId)
            },
        ) { _, _ ->
            val parsed = parseProcessData(reversalId)
            assertEquals("-20.00", parsed.vatSlots[0].toPlainString(), "19% slot negated")
            assertEquals("-3.00", parsed.vatSlots[4].toPlainString(), "the tip must be reversed too")
            assertEquals(
                0,
                parsed.vatTotal.compareTo(parsed.paymentTotal),
                "a storno that drops the tip signs an unbalanced Beleg: ${parsed.raw}",
            )
        }
    }
}
