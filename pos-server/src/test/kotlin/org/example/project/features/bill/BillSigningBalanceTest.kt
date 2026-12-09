package org.example.project.features.bill

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.promotion.PromotionDto
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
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
 * Pins the H3c fix: the signed `Kassenbeleg-V1` ProcessData must ALWAYS balance
 * (`Σ Umsatz` over the 5 brutto slots == `Σ Zahlung`), for both an EMPLOYEE tip
 * (TrinkgeldAN, modelled non-taxable in the 0%/key-5 slot) and an OWNER tip
 * (TrinkgeldAG, taxed and folded proportionally into the item VAT rates).
 *
 * An EMPLOYEE tip is deliberately NOT a `bill.vatDetails` row — it is non-taxable and is not
 * turnover. It is carried outside the VAT breakdown and reaches the signed payload through
 * `ProcessDataBuilder`'s `nonTaxableExtra`, which puts it in that same 5th ("nicht steuerbar")
 * brutto slot, so the Beleg balances exactly as before (Σ Umsatz 23.00 == Σ Zahlung 23.00).
 *
 * What this class guards is the tip going missing from BOTH — absent from `vatDetails` and never
 * handed to the builder — while payments still include it. That signs an unbalanced Beleg
 * (`Beleg^20.00_..._0.00^23.00:Bar` — Σ Umsatz 20.00 ≠ Σ Zahlung 23.00), which an auditor's
 * verification tool flags. The OWNER case balances by a different route (the tip is taxed into the
 * item rates) and is guarded here against regression.
 */
@Tag("testdb")
@DisplayName("Bill signing balance — tip modelling (H3c)")
class BillSigningBalanceTest {
    private val deviceId = "tip-balance-device"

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
                .fold(BigDecimal.ZERO) { acc, tender -> acc + BigDecimal(tender.substringBefore(":")) }
        return ParsedProcessData(vatSlots, paymentTotal, processData)
    }

    private lateinit var db: TestDbScope

    private fun createTerminal() = db.seed.terminal(deviceId, "TERM-TIP-BALANCE")

    /**
     * The Kassenbeleg-V1 of sale [billId] as the bill signer builds it, from the stored records
     * (`KassenbelegInput.forSale`). On TestDb (step 5 S4e) this replaces the entity twins of that build
     * (`entitySaleKassenbeleg`, the entity overload of `ProcessDataBuilder.build`), which `BillKassenbelegParityTest`
     * held equal to it on H2.
     */
    private fun saleKassenbeleg(billId: Long): String {
        val repositories = db.seed.billRepositories()
        return db.seed.read {
            ProcessDataBuilder.buildKassenbeleg(
                KassenbelegInput.forSale(
                    bill = repositories.bills.findRecord(billId)!!,
                    vat = repositories.vatDetails.byBill(billId),
                    payments = repositories.payments.byBill(billId),
                ),
            )
        }
    }

    /** The Kassenbeleg-V1 of the Storno of [originalId], from the records (`KassenbelegInput.forStorno`). */
    private fun stornoKassenbeleg(originalId: Long): String {
        val repositories = db.seed.billRepositories()
        val reverseId = db.sql.long("SELECT id FROM bill WHERE deleted_bill_id = ?", originalId)
        return db.seed.read {
            ProcessDataBuilder.buildKassenbeleg(
                KassenbelegInput.forStorno(
                    original = repositories.bills.findRecord(originalId)!!,
                    originalVatTotals = repositories.vatDetails.byBill(originalId).map { it.totalAmount.toBigDecimal() },
                    reverseVat = repositories.vatDetails.byBill(reverseId),
                    refunded = repositories.payments.refundsOf(listOf(reverseId)).getValue(reverseId),
                ),
            )
        }
    }

    /** Bill [billId]'s VAT rows: (vat id, total, net, vat), by id. */
    private fun vatRows(billId: Long): List<Map<String, Any?>> =
        db.sql.rows("SELECT vat_id, total_amount, net_amount, vat_amount FROM bill_vat_detail WHERE bill_id = ? ORDER BY id", billId)

    private fun createBill(
        employee: EmployeeRecord,
        request: BillDto.CreateBillRequestDto,
    ): Long = runBlocking { GlobalContext.get().get<BillService>().createBill(employee.id.toString(), deviceId, request) }.billId

    /**
     * Seeds a one-item (20.00 @ 19%) session, has [billingEmployee] close it with a 3.00 tip
     * paid 23.00 cash via the real service, then rebuilds the signed Kassenbeleg-V1 ProcessData
     * exactly as production does and returns it parsed.
     */
    private fun runTipCase(
        billingEmployee: EmployeeRecord,
        tableSuffix: String,
    ): ParsedProcessData {
        val seed = db.seed
        // Rates A(19%) + B(7%); add the non-taxable 0% rate (key-5) an employee tip needs.
        val vats = seed.defaultVatRates()
        seed.vat("C", "Zero", "0.0000")
        val vat19 = vats.first()
        val cash = seed.paymentType("Cash_$tableSuffix", isCash = true)
        // The closer owns the session (works for ADMIN too — isManager() is MANAGER-only).
        val tws = seed.tableWithSession("TIPBAL_$tableSuffix", owner = billingEmployee.id)
        val category = seed.category("Tip Balance Cat $tableSuffix")
        val product = seed.product(category.id, "Tip Balance Product $tableSuffix", "TB_$tableSuffix", "20.0000")
        createTerminal()
        val itemId = seed.orderLine(tws.sessionId, product.id, vat19, "20.00")

        val billId =
            createBill(
                billingEmployee,
                BillDto.CreateBillRequestDto(
                    tableSessionId = tws.sessionId,
                    orderItems = listOf(itemId),
                    billAmount = "20.00",
                    tips = "3.00",
                    payments = listOf(PaymentDto.PaymentRequest(amount = "23.00", paymentTypeId = cash.id)),
                ),
            )
        return parse(saleKassenbeleg(billId))
    }

    @Test
    fun `employee tip - signed Beleg balances with the tip in the 0pct slot`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                // MANAGER is non-ADMIN -> tipRecipient EMPLOYEE (TrinkgeldAN).
                val manager = scope.seed.manager(employeeNumber = "TB_MGR", username = "tb_mgr")
                val parsed = runTipCase(manager, "EMP")

                assertEquals(
                    0,
                    parsed.vatTotal.compareTo(parsed.paymentTotal),
                    "signed Beleg must balance: Σ Umsatz (${parsed.vatTotal}) == Σ Zahlung " +
                        "(${parsed.paymentTotal}); processData=${parsed.raw}",
                )
                assertEquals(
                    0,
                    parsed.paymentTotal.compareTo(BigDecimal("23.00")),
                    "sanity: payments total 23.00 (20 item + 3 tip); got ${parsed.paymentTotal}",
                )
                // Tip is non-taxable -> lands in the 5th (0%/key-5) brutto slot.
                assertEquals(
                    0,
                    parsed.vatSlots[4].compareTo(BigDecimal("3.00")),
                    "employee tip must occupy the 0% slot (=3.00); slots=${parsed.vatSlots}",
                )
                // Item revenue stays in the 19% slot, untaxed-tip-free.
                assertEquals(
                    0,
                    parsed.vatSlots[0].compareTo(BigDecimal("20.00")),
                    "item revenue must stay 20.00 in the 19% slot; slots=${parsed.vatSlots}",
                )
            },
        ) { _, _ -> }

    @Test
    fun `owner tip - signed Beleg balances with the tip taxed into the item rate`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                // ADMIN -> tipRecipient OWNER (TrinkgeldAG): taxed, folded into the item VAT rate.
                val admin = scope.seed.admin(employeeNumber = "TB_ADM", username = "tb_adm")
                val parsed = runTipCase(admin, "OWN")

                assertEquals(
                    0,
                    parsed.vatTotal.compareTo(parsed.paymentTotal),
                    "signed Beleg must balance: Σ Umsatz (${parsed.vatTotal}) == Σ Zahlung " +
                        "(${parsed.paymentTotal}); processData=${parsed.raw}",
                )
                assertEquals(
                    0,
                    parsed.paymentTotal.compareTo(BigDecimal("23.00")),
                    "sanity: payments total 23.00 (20 item + 3 tip); got ${parsed.paymentTotal}",
                )
                // Owner tip is taxed and folded into the 19% item slot; the 0% slot stays empty.
                assertEquals(
                    0,
                    parsed.vatSlots[0].compareTo(BigDecimal("23.00")),
                    "owner tip must fold into the 19% slot (=23.00); slots=${parsed.vatSlots}",
                )
                assertEquals(
                    0,
                    parsed.vatSlots[4].compareTo(BigDecimal("0.00")),
                    "owner tip must NOT occupy the 0% slot; slots=${parsed.vatSlots}",
                )
            },
        ) { _, _ -> }

    /**
     * Seeds a one-item (20.00 @ 19%) session, bills it via the real service (single 20.00 cash
     * payment, no tip — keeps the balance check unambiguous), then stornos it via
     * [BillService.deleteBill] and rebuilds the signed Kassenbeleg-V1 ProcessData as the Storno path does, from the
     * REAL negated `BillVatDetail` rows and the REAL refundedBillId-stamped payments that `deleteBill` wrote to the DB
     * (not hand-crafted). Returns it parsed.
     *
     * For this non-training fixture the Storno's Bon type resolves to BELEG (DSFinV-K Tz. 4.2.1/4.2.2: a TSE-secured
     * storno must be a "Beleg" with negated amounts, not "AVBelegstorno" — see the `determineBonTyp` comment in
     * DsfinvkExportServiceImpl, which already emits BON_TYP="Beleg" for stornos and would otherwise disagree with
     * what gets signed).
     */
    private fun runStornoCase(
        billingEmployee: EmployeeRecord,
        tableSuffix: String,
    ): ParsedProcessData {
        val seed = db.seed
        val vat19 = seed.defaultVatRates().first()
        val cash = seed.paymentType("Cash_$tableSuffix", isCash = true)
        val tws = seed.tableWithSession("STORNO_$tableSuffix", owner = billingEmployee.id)
        val category = seed.category("Storno Cat $tableSuffix")
        val product = seed.product(category.id, "Storno Product $tableSuffix", "ST_$tableSuffix", "20.0000")
        createTerminal()
        val itemId = seed.orderLine(tws.sessionId, product.id, vat19, "20.00")

        val billId =
            createBill(
                billingEmployee,
                BillDto.CreateBillRequestDto(
                    tableSessionId = tws.sessionId,
                    orderItems = listOf(itemId),
                    billAmount = "20.00",
                    tips = "0.00",
                    payments = listOf(PaymentDto.PaymentRequest(amount = "20.00", paymentTypeId = cash.id)),
                ),
            )

        runBlocking {
            GlobalContext.get().get<BillService>().deleteBill(
                employeeId = billingEmployee.id.toString(),
                deviceId = deviceId,
                billId = billId.toString(),
                deletingReason = "storno signing test",
            )
        }

        return parse(stornoKassenbeleg(billId))
    }

    /**
     * An OWNER tip (TrinkgeldAG) is taxable at the rate of the underlying supply — Anhang I p. 120
     * signs it in the 19 % container. That does not change when a promotion discounts the items to
     * zero: the supply still happened at 19 %, only its price did not. The signed Beleg must therefore
     * carry the tip in the item's rate slot, never in the 0 % (nicht steuerbar) slot that belongs to
     * an EMPLOYEE tip.
     *
     * Fixture: one 20.00 @19% item, a 20.00 FIXED_AMOUNT bill-wide promotion, the ADMIN (OWNER)
     * closes with a 3.00 tip, paid 3.00 cash.
     */
    @Test
    fun `owner tip on a fully discounted bill - taxed at the item rate not the 0pct slot`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                val seed = scope.seed
                val admin = seed.admin(employeeNumber = "TB_FD", username = "tb_fd")
                val vat19 = seed.defaultVatRates()[0]
                seed.vat("C", "Zero", "0.0000")
                val cash = seed.paymentType("Cash_FD", isCash = true)
                val tws = seed.tableWithSession("FDPROMO", owner = admin.id)
                val category = seed.category("FD Cat")
                val product = seed.product(category.id, "FD A", "FD_A", "20.0000")
                createTerminal()
                val item = seed.orderLine(tws.sessionId, product.id, vat19, "20.00")
                val promo = seed.promotion("20.00 off bill", DiscountType.FIXED_AMOUNT, "20.00", PromotionScope.BILL_WIDE, admin.id)

                val billId =
                    createBill(
                        admin,
                        BillDto.CreateBillRequestDto(
                            tableSessionId = tws.sessionId,
                            orderItems = listOf(item),
                            billAmount = "20.00",
                            tips = "3.00",
                            payments = listOf(PaymentDto.PaymentRequest(amount = "3.00", paymentTypeId = cash.id)),
                            promotions = listOf(PromotionDto.PromotionApplyRequestDto(promotionId = promo, orderItemId = null)),
                        ),
                    )

                val parsed = parse(saleKassenbeleg(billId))
                assertEquals(
                    0,
                    parsed.vatTotal.compareTo(parsed.paymentTotal),
                    "signed Beleg must balance: Σ Umsatz (${parsed.vatTotal}) == Σ Zahlung (${parsed.paymentTotal}); " +
                        "processData=${parsed.raw}",
                )
                assertEquals(
                    0,
                    parsed.vatSlots[0].compareTo(BigDecimal("3.00")),
                    "owner tip on a fully discounted 19% bill must be taxed in the 19% slot (=3.00); slots=${parsed.vatSlots}",
                )
                assertEquals(
                    0,
                    parsed.vatSlots[4].compareTo(BigDecimal.ZERO),
                    "owner tip must NOT fall into the 0% (nicht steuerbar) slot; slots=${parsed.vatSlots}",
                )
                val tipRow = vatRows(billId).single { it["vat_id"] == vat19 }
                val net = tipRow.decimal("net_amount")
                val vat = tipRow.decimal("vat_amount")
                assertEquals(0, net.compareTo(BigDecimal("2.52")), "tip net 3.00/1.19; got $net")
                assertEquals(0, vat.compareTo(BigDecimal("0.48")), "tip VAT 3.00-2.52; got $vat")
            },
        ) { _, _ -> }

    /**
     * RA-1 signing guard: a BILL_WIDE promotion across two VAT rates must still produce a balanced
     * signed Kassenbeleg. The bill-wide deduction is now split by a penny-exact largest-remainder
     * apportionment (was a scale-4 proportional split that re-rounded per group), so the per-rate
     * `BillVatDetail.totalAmount` sum equals `paidAmount` EXACTLY — createBill must NOT throw the
     * `Σ vatDetails == paidAmount` validation, and `Σ Umsatz == Σ Zahlung` on the signed Beleg.
     *
     * Fixture: 5.00@19% + 5.00@7% (billAmount 10.00), a 0.05 FIXED_AMOUNT bill-wide promo, paid 9.95.
     * The apportionment breaks the equal-remainder tie on the lower rate → 19%→4.98, 7%→4.97 (Σ 9.95).
     */
    @Test
    fun `bill-wide promotion two rates - signed Beleg balances and vatDetails sum to paid`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                val seed = scope.seed
                val admin = seed.admin(employeeNumber = "TB_BW", username = "tb_bw")
                val vats = seed.defaultVatRates()
                val cash = seed.paymentType("Cash_BW", isCash = true)
                val tws = seed.tableWithSession("BWPROMO", owner = admin.id)
                val category = seed.category("BW Cat")
                val productA = seed.product(category.id, "BW A", "BW_A", "5.0000")
                val productB = seed.product(category.id, "BW B", "BW_B", "5.0000")
                createTerminal()
                val a = seed.orderLine(tws.sessionId, productA.id, vats[0], "5.00")
                val b = seed.orderLine(tws.sessionId, productB.id, vats[1], "5.00")
                val promo = seed.promotion("0.05 off bill", DiscountType.FIXED_AMOUNT, "0.05", PromotionScope.BILL_WIDE, admin.id)

                val billId = billWide(admin, tws.sessionId, listOf(a, b), cash.id, promo)

                val vatSum = vatRows(billId).fold(BigDecimal.ZERO) { acc, row -> acc + row.decimal("total_amount") }
                assertEquals(
                    0,
                    vatSum.compareTo(BigDecimal("9.95")),
                    "Σ BillVatDetail.totalAmount ($vatSum) must equal paidAmount (9.95) after the " +
                        "largest-remainder bill-wide split",
                )
                val parsed = parse(saleKassenbeleg(billId))
                assertEquals(
                    0,
                    parsed.vatTotal.compareTo(parsed.paymentTotal),
                    "signed bill-wide-promo Beleg must balance: Σ Umsatz (${parsed.vatTotal}) == " +
                        "Σ Zahlung (${parsed.paymentTotal}); processData=${parsed.raw}",
                )
                assertEquals(
                    0,
                    parsed.paymentTotal.compareTo(BigDecimal("9.95")),
                    "sanity: payments total 9.95 (10.00 items − 0.05 promo); got ${parsed.paymentTotal}",
                )
            },
        ) { _, _ -> }

    /** Bills [items] (10.00 in all) with the bill-wide [promotion], paid 9.95 cash by [admin]; the bill id. */
    private fun billWide(
        admin: EmployeeRecord,
        sessionId: Long,
        items: List<Long>,
        cashTypeId: Long,
        promotion: Long,
    ): Long =
        createBill(
            admin,
            BillDto.CreateBillRequestDto(
                tableSessionId = sessionId,
                orderItems = items,
                billAmount = "10.00",
                tips = "0.00",
                payments = listOf(PaymentDto.PaymentRequest(amount = "9.95", paymentTypeId = cashTypeId)),
                promotions = listOf(PromotionDto.PromotionApplyRequestDto(promotionId = promotion, orderItemId = null)),
            ),
        )

    /**
     * RA-1 Finding 2 regression guard: two DISTINCT `Vat` entities are allowed to share the SAME
     * rate (`VatServiceImpl` only enforces uniqueness on `vatClass`, not `vatRate`). The bill-wide
     * apportionment used to key its weights straight off `vat.vatRate` via a single `associate`
     * call, which silently collapsed the two same-rate entities into one (last-write-wins),
     * dropping one entity's weight and double-subtracting the surviving share from BOTH VAT
     * groups — unbalancing `Σ vatDetails` and making `createBill` throw the payment/VAT mismatch
     * validation for an otherwise perfectly legitimate bill.
     *
     * Fixture: two 19% Vat entities ("A" and a second same-rate entity), groups 6.00 + 4.00
     * (billAmount 10.00), a 0.05 FIXED_AMOUNT bill-wide promo, paid 9.95. The fix apportions per
     * RATE first (both groups share rate 0.19, combined weight 10.00 -> the whole 0.05 share),
     * then splits that rate's share back across the two entities weighted 6:4 -> 0.03 / 0.02
     * (exact, no remainder tie), so 19%-A -> 5.97 and 19%-B -> 3.98 (Σ 9.95 == paid).
     */
    @Test
    fun `bill-wide promotion two Vat entities same rate - signed Beleg balances and vatDetails sum to paid`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                val seed = scope.seed
                val admin = seed.admin(employeeNumber = "TB_BWSR", username = "tb_bwsr")
                val vat19a = seed.defaultVatRates().first()
                val vat19b = seed.vat("A2", "Normal2", "0.1900")
                val cash = seed.paymentType("Cash_BWSR", isCash = true)
                val tws = seed.tableWithSession("BWSRPROMO", owner = admin.id)
                val category = seed.category("BWSR Cat")
                val productA = seed.product(category.id, "BWSR A", "BWSR_A", "6.0000")
                val productB = seed.product(category.id, "BWSR B", "BWSR_B", "4.0000")
                createTerminal()
                val a = seed.orderLine(tws.sessionId, productA.id, vat19a, "6.00")
                val b = seed.orderLine(tws.sessionId, productB.id, vat19b, "4.00")
                val promo = seed.promotion("0.05 off bill", DiscountType.FIXED_AMOUNT, "0.05", PromotionScope.BILL_WIDE, admin.id)

                val billId = billWide(admin, tws.sessionId, listOf(a, b), cash.id, promo)

                val rows = vatRows(billId)
                val vatSum = rows.fold(BigDecimal.ZERO) { acc, row -> acc + row.decimal("total_amount") }
                assertEquals(
                    0,
                    vatSum.compareTo(BigDecimal("9.95")),
                    "Σ BillVatDetail.totalAmount ($vatSum) must equal paidAmount (9.95) even when " +
                        "two distinct same-rate Vat entities are involved",
                )
                assertEquals(2, rows.size, "one BillVatDetail per Vat entity, not merged by rate")
                val parsed = parse(saleKassenbeleg(billId))
                assertEquals(
                    0,
                    parsed.vatTotal.compareTo(parsed.paymentTotal),
                    "signed same-rate-collision Beleg must balance: Σ Umsatz (${parsed.vatTotal}) == " +
                        "Σ Zahlung (${parsed.paymentTotal}); processData=${parsed.raw}",
                )
                assertEquals(
                    0,
                    parsed.paymentTotal.compareTo(BigDecimal("9.95")),
                    "sanity: payments total 9.95 (10.00 items − 0.05 promo); got ${parsed.paymentTotal}",
                )
            },
        ) { _, _ -> }

    @Test
    fun `storno - signed processData is a Beleg with negated amounts, not AVBelegstorno`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                val admin = scope.seed.admin(employeeNumber = "TB_STN", username = "tb_stn")
                val parsed = runStornoCase(admin, "STN")

                assertTrue(
                    parsed.raw.startsWith("Beleg^"),
                    "TSE-secured storno must sign as Beleg^... (DSFinV-K Tz. 4.2.1/4.2.2), matching " +
                        "DsfinvkExportServiceImpl.determineBonTyp()'s BON_TYP=Beleg for storno; " +
                        "got ${parsed.raw}",
                )
                assertTrue(
                    !parsed.raw.startsWith("AVBelegstorno"),
                    "storno must NOT sign as AVBelegstorno (TSE Tz. 4.2.1/4.2.2 forbids it); got ${parsed.raw}",
                )
                assertEquals(
                    0,
                    parsed.vatTotal.compareTo(parsed.paymentTotal),
                    "signed storno Beleg must balance: Σ Umsatz (${parsed.vatTotal}) == Σ Zahlung " +
                        "(${parsed.paymentTotal}); processData=${parsed.raw}",
                )
                assertEquals(
                    0,
                    parsed.vatTotal.compareTo(BigDecimal("-20.00")),
                    "storno brutto total must be the negated original sale (-20.00); got " +
                        "${parsed.vatTotal}; processData=${parsed.raw}",
                )
                assertEquals(
                    0,
                    parsed.paymentTotal.compareTo(BigDecimal("-20.00")),
                    "storno payment total must be the negated original payment (-20.00); got " +
                        "${parsed.paymentTotal}; processData=${parsed.raw}",
                )
            },
        ) { _, _ -> }
}
