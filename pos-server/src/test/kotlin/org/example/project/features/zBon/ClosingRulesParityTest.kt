package org.example.project.features.zBon

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.zBon.data.service.ZBonPfandAggregator
import org.example.project.features.zBon.domain.DrawerCashDerivation
import org.example.project.features.zBon.domain.EmployeeTipPayoutLedger
import org.example.project.features.zBon.domain.OpenPeriodTips
import org.example.project.features.zBon.domain.ZBonOwnerTipRule
import org.example.project.features.zBon.domain.ZBonRevenueRule
import org.example.project.features.zBon.domain.models.NewEmployeeZBonSummary
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.features.zBon.domain.repository.ZBonSummaryRepository
import org.example.project.testutils.seed.SeededTippedDay.Sale
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.receivableTender
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.sales.markDeposit
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.zBons
import org.example.project.testutils.seed.zbonparity.ParityLines
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The closing's pure rules on records equal what base's entity rules answered on the same day (step 5 S4q: the entity
 * rules, `LegacyClosingRules`, no longer run here; their answers were recorded once from the H2/Exposed run at
 * `c01ede19b` into `zbon-parity/closing-rules.expected.tsv`).
 *
 * The day: a first closing of a tipped day (cash and card employee tips), then a cash payout and a bank/payroll
 * settlement against it; then an open period with cash and card employee tips, an owner tip, a voucher payment, Pfand
 * deposits and returns at two rates, a Storno pair, a Zahlartwechsel (Storno + Neubuchung), a training bill, a
 * legacy bill whose employee tip is still a 0 % VAT row, and three clearing bills: one whose invoice names its
 * original (opened on account), one whose invoice names none, one that took no cash. Every rule is rendered from the
 * record side after the seed and compared with the recording: the drawer's takings (every field, tender names and their
 * order), the unbooked cash takings, the open-period tips, the Pfand split (key text included), the revenue and tip
 * rules, and the ledger positions of the real closing and of two hand-made closings (one legacy, one not).
 * `BigDecimal` is rendered with its scale, so a scale difference fails too. Ids are rendered as their rank among the
 * table's rows (bills, Kassenbuch headers, payouts), employees by number, the payout's date-dependent Beleg number
 * prefix masked, `createdAt` as `t`; the two lines the drawer's own start and the ledger's timestamps need are asserted
 * against the stored rows instead.
 */
@DisplayName("The closing's rules on records equal base's entity rules (recorded)")
@Tag("testdb")
class ClosingRulesParityTest {
    private lateinit var db: TestDbScope
    private val day = listOf(Sale("anna", "3.00"), Sale("anna", "2.00", byCard = true), Sale("bert", "4.00"))
    private val fixture by lazy { ClosingTippedDay(db.seed, "closing-rules-parity", "CRP") }

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private inline fun <reified T : Any> koin(): T = GlobalContext.get().get()

    @Test
    fun `every record rule equals base's entity rule`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val closed = fixture.close(client)
            assertEquals(
                HttpStatusCode.Created,
                fixture.payOut(client, closed.id, fixture.waiters.getValue("anna").toString(), "2.00").status,
            )
            assertEquals(
                HttpStatusCode.Created,
                fixture
                    .payOut(client, closed.id, fixture.waiters.getValue("bert").toString(), "1.50", method = TipPayoutMethod.BANK_PAYROLL)
                    .status,
            )
            fixture.sell(Sale("anna", "1.00"))
            fixture.sell(Sale("bert", "2.50", byCard = true))
            seedOpenPeriod()

            val rec = ParityLines()
            db.seed.read {
                assertTakings(rec)
                assertUnbookedCashTakings(rec)
                assertOpenPeriodTips(rec)
                assertPfand(rec)
                assertRevenueAndTipRules(rec, closed.id)
                assertLedger(rec, "ledger.real", closed.id, expectPositions = true)
            }
            // Made after the open-period comparisons: each ends today at 23:59:59, so it would end the open period.
            val handMade = seedHandMadeClosings()
            db.seed.read { handMade.forEachIndexed { i, id -> assertLedger(rec, "ledger.handmade$i", id, expectPositions = false) } }
            rec.assertEqualsRecorded("closing-rules.expected.tsv")
        }

    // ---------------------------------------------------------------- renderings of the record side

    private fun billRanks(): List<Long> = db.sql.longs("SELECT id FROM bill ORDER BY id")

    private fun headerRanks(): List<Long> = db.sql.longs("SELECT id FROM kassenbuch_header ORDER BY id")

    private fun List<Long>.rank(id: Long) = indexOf(id) + 1

    private fun assertTakings(rec: ParityLines) {
        val drawer = koin<DrawerCashDerivation>()
        val ranks = billRanks()
        val since = drawer.openPeriodStart()
        assertEquals(
            db.seed
                .zBons()
                .maxBy { it.id }
                .endTime,
            since,
            "the open period starts where the last closing ended",
        )

        val unclosed = drawer.unclosedBills(since)
        val active = drawer.activeBills(unclosed)
        rec.put("takings.unclosed", unclosed.map { ranks.rank(it.id) })
        rec.put("takings.active", active.map { ranks.rank(it.id) })
        rec.put("takings.sale", drawer.saleBills(active).map { ranks.rank(it.id) })
        rec.put("takings.clearing", drawer.clearingBills(active).map { ranks.rank(it.id) })
        assertTrue(drawer.clearingBills(active).size == 3, "three clearing bills in the open period")

        val record = drawer.derive(active, drawer.vatDetailsByBill(active), drawer.paymentsByBill(active))
        rec.put("takings.revenueGross", record.revenueGross)
        rec.put("takings.nonTaxableTips", record.nonTaxableTips)
        rec.put("takings.saleNonCashByType", record.saleNonCashByType.map { (key, amount) -> key.name to amount })
        rec.put("takings.clearingCashByReceivableTender", record.clearingCashByReceivableTender.map { (key, amount) -> key?.name to amount })
        rec.put("takings.totalNonCashWithdrawals", record.totalNonCashWithdrawals)
        rec.put("takings.clearingCash", record.clearingCash)
        rec.put("takings.netCashAmount", record.netCashAmount)
        assertTrue(record.saleNonCashByType.size >= 2, "card and voucher tender: ${record.saleNonCashByType}")
        assertEquals(2, record.clearingCashByReceivableTender.size, "one resolved and one unresolved tender")
        assertTrue(record.nonTaxableTips.signum() > 0, "employee tips outside the VAT rows")
        // The recorded tender keys carried their ids; the id of the resolved one is the receivable tender's.
        assertEquals(
            db.seed.paymentTypeByName("Rechnung_CRP").id,
            record.clearingCashByReceivableTender.entries
                .first()
                .key!!
                .id,
        )
    }

    private fun assertUnbookedCashTakings(rec: ParityLines) {
        val record = koin<DrawerCashDerivation>().unbookedCashTakings()
        rec.put("unbookedCashTakings", record)
        assertTrue(record.signum() > 0)
    }

    private fun assertOpenPeriodTips(rec: ParityLines) {
        val drawer = koin<DrawerCashDerivation>()
        val tips = OpenPeriodTips(drawer, koin())
        val current = tips.current().map { listOf(it.employee.employeeNumber, it.total, it.cash, it.card) }
        rec.put("openPeriodTips", current)
        assertTrue(current.size >= 2, "two waiters hold open-period tips: $current")
        assertTrue(current.any { (it[3] as BigDecimal).signum() > 0 }, "a card part")

        val active = drawer.activeBills(drawer.unclosedBills(drawer.openPeriodStart()))
        val ofRecords = tips.of(active, drawer.paymentsByBill(active)).map { listOf(it.employee.employeeNumber, it.total, it.cash, it.card) }
        assertEquals(current, ofRecords, "the closing's overload over its own active bills")
    }

    private fun assertPfand(rec: ParityLines) {
        val drawer = koin<DrawerCashDerivation>()
        val active = drawer.activeBills(drawer.unclosedBills(drawer.openPeriodStart()))
        val items = koin<OrderItemRepository>().byBills(active.map { it.id })
        val products = koin<ProductRepository>().findByIds(items.map { it.productId }.distinct())
        val split = ZBonPfandAggregator.aggregate(items, products).map { (rate, t) -> Triple(rate, t.deposit, t.returned) }
        rec.put("pfand", split)
        assertEquals(setOf("19", "7"), split.map { it.first }.toSet(), "key text is the whole percent")
    }

    private fun assertRevenueAndTipRules(
        rec: ParityLines,
        closedId: Long,
    ) {
        val drawer = koin<DrawerCashDerivation>()
        val bills = koin<BillRepository>()
        val periods =
            listOf(
                drawer.unclosedBills(drawer.openPeriodStart()).map { it.id },
                db.sql.longs("SELECT id FROM bill WHERE zbon_id = ? ORDER BY id", closedId),
            )
        periods.forEachIndexed { i, ids ->
            val tag = "rules.period${i + 1}"
            val records = bills.byIds(ids)
            val active = drawer.activeBills(records)
            rec.put("$tag.posRevenueOf", ZBonRevenueRule.posRevenueOf(records))
            rec.put("$tag.saleRevenue", ZBonRevenueRule.saleRevenue(drawer.saleBills(active)))
            rec.put("$tag.ownerTips", ZBonOwnerTipRule.ownerTips(active))
            rec.put("$tag.employeeTips", ZBonOwnerTipRule.employeeTips(active))
            rec.put("$tag.isOwnerTip", records.sortedBy { it.id }.map { ZBonOwnerTipRule.isOwnerTip(it) })
        }
        val open = bills.byIds(periods[0])
        assertTrue(ZBonOwnerTipRule.ownerTips(drawer.activeBills(open)).signum() > 0, "an owner tip in the open period")
    }

    private fun assertLedger(
        rec: ParityLines,
        tag: String,
        zBonId: Long,
        expectPositions: Boolean,
    ) {
        val record = koin<ZBonRecordRepository>().findById(zBonId)!!
        val summaries = koin<ZBonSummaryRepository>().employeeSummariesOf(zBonId)
        val ledger = koin<EmployeeTipPayoutLedger>()
        val employees = koin<EmployeeRepository>()
        val roles = summaries.associate { it.employeeId to employees.getEmployeeById(it.employeeId)!!.role }
        val numbers = employees.employeeNumbersByIds(summaries.map { it.employeeId })

        val legacyClosing = ZBonOwnerTipRule.isLegacyClosing(record, summaries) { roles.getValue(it) }
        rec.put("$tag.isLegacyClosing", legacyClosing)
        rec.put(
            "$tag.carries",
            summaries.sortedBy { it.id }.map {
                numbers.getValue(it.employeeId) to
                    ZBonOwnerTipRule.summaryCarriesOwnerTip(roles.getValue(it.employeeId), legacyClosing)
            },
        )
        rec.put("$tag.isPayable", ledger.isPayable(record))

        val positions = ledger.positions(record)
        assertEquals(
            positions.map { it.employee.employeeNumber to it.remaining },
            ledger.positions(record, summaries).map {
                it.employee.employeeNumber to
                    it.remaining
            },
        )
        val payoutIds = positions.flatMap { p -> p.records.map { it.payoutId } }.distinct().sorted()
        val headers = headerRanks()
        rec.put(
            "$tag.positions",
            positions.map { p ->
                listOf(
                    p.employee.employeeNumber,
                    p.tipTotal,
                    p.paidOut,
                    p.remaining,
                    p.records.map { r ->
                        listOf(
                            payoutIds.indexOf(r.payoutId) + 1,
                            r.kassenbuchHeaderId?.let { headers.rank(it) },
                            r.belegNr?.replaceFirst(Regex("^\\d{4}-\\d{2}-"), "YYYY-MM-"),
                            r.amount,
                            "t",
                            r.reversed,
                            r.method,
                        )
                    },
                )
            },
        )
        rec.put("$tag.positionOf", summaries.map { ledger.positionOf(record, it.employeeId)?.remaining })
        if (expectPositions) {
            assertTrue(positions.size == 2, "both waiters hold payable tips: $positions")
            assertTrue(positions.all { it.records.isNotEmpty() }, "each waiter has a payout row")
        } else {
            assertEquals(emptyList(), positions, "a hand-made closing books no EMPLOYEE_TIP line, so it is not payable")
        }
    }

    // ---------------------------------------------------------------- seed

    /**
     * The open period's hand-written bills (the fixture's two sales go through the bill service), through the row
     * builder: no repository writes a bill with a chosen number, Storno link or clearing invoice.
     */
    private fun seedOpenPeriod() {
        val seed = db.seed
        val rows = db.fiscalRows
        val admin = seed.employeeByUsername("admin").id
        val anna = fixture.waiters.getValue("anna")
        val now = currentTimeStamp()
        val vatA = "A"
        val vatB = "B"
        val rateA = BigDecimal("0.19")
        val rateB = BigDecimal("0.07")
        val cash = seed.paymentTypeByName("Cash_CRP").id
        val card = seed.paymentTypeByName("Card_CRP").id
        val voucher = seed.paymentType("Gutschein_CRP", isCash = false, isVoucher = true).id
        val onAccount = seed.receivableTender("Rechnung_CRP")
        val tws = seed.tableWithSession("CRP-OPEN")
        val category = seed.category("CRP Pfand")
        val deposit = seed.product(category.id, "Pfand 0,25", "CRP_DEP", "0.2500")
        val depositReturn = seed.product(category.id, "Leergut", "CRP_RET", "-0.1500")
        val drink = seed.product(category.id, "Saft", "CRP_DRINK", "3.0000")
        seed.markDeposit(deposit.id)
        check(seed.rows.update("product", mapOf("is_deposit_return" to true), mapOf("id" to depositReturn.id)) == 1L)
        val shop = seed.firstShop().shopId

        var n = 0

        @Suppress("LongParameterList")
        fun bill(
            gross: String,
            employee: UUID = admin,
            tips: String = "0.00",
            recipient: TipRecipient = TipRecipient.EMPLOYEE,
            vat: List<Pair<Pair<String, BigDecimal>, String>> = listOf((vatA to rateA) to gross),
            tenders: List<Pair<Long, String>> = listOf(cash to gross),
            deletingReason: String? = null,
            deletedBillId: Long? = null,
            stornoReason: StornoReason? = null,
            rebooksBillId: Long? = null,
            isTraining: Boolean? = null,
            clearsSalesInvoiceId: Long? = null,
        ): Long {
            val amount = BigDecimal(gross)
            val tip = BigDecimal(tips)
            val created =
                rows.bill(
                    employeeId = employee,
                    tableSessionId = tws.sessionId,
                    billNumber = "CRP-${n++}",
                    billAmount = amount,
                    paidAmount = amount + tip,
                    startTime = now,
                    endTime = now,
                    tipRecipient = recipient,
                    tips = tip,
                    deletingReason = deletingReason,
                    deletedBillId = deletedBillId,
                    stornoReason = stornoReason,
                    rebooksBillId = rebooksBillId,
                    isTraining = isTraining,
                    clearsSalesInvoiceId = clearsSalesInvoiceId,
                )
            vat.forEach { (rate, total) ->
                val t = BigDecimal(total)
                val net = t.divide(BigDecimal.ONE + rate.second, 2, RoundingMode.HALF_UP)
                rows.billVatDetail(billId = created, vatId = rate.first, vatAmount = t - net, netAmount = net, totalAmount = t)
            }
            tenders.forEach { (type, paid) ->
                rows.payment(
                    billId = created,
                    paymentTypeId = type,
                    amount = BigDecimal(paid),
                    paymentStatus = PaymentStatus.COMPLETED,
                    paymentTime = now,
                    currency = "EUR",
                    createsReceivable = type == onAccount.id,
                )
            }
            return created
        }

        fun item(
            billId: Long,
            productId: Long,
            rate: String,
            price: String,
        ) = rows.orderItem(
            sessionId = tws.sessionId,
            productId = productId,
            unitPrice = BigDecimal(price),
            itemStatus = ItemStatus.PAID,
            vatId = rate,
            billId = billId,
            finalPrice = BigDecimal(price),
            discount = BigDecimal.ONE,
            customPrice = false,
            transferred = false,
        )

        // Owner tip (taxed into the rates), paid by card.
        bill("12.50", tips = "1.50", recipient = TipRecipient.OWNER, vat = listOf((vatA to rateA) to "14.00"), tenders = listOf(card to "14.00"))
        // Voucher + cash, two rates, with Pfand deposit and return lines at both.
        val pfand = bill("10.20", vat = listOf((vatA to rateA) to "6.10", (vatB to rateB) to "4.10"), tenders = listOf(voucher to "5.00", cash to "5.20"))
        item(pfand, drink.id, vatA, "6.00")
        item(pfand, deposit.id, vatA, "0.2500")
        item(pfand, depositReturn.id, vatA, "-0.1500")
        item(pfand, drink.id, vatB, "3.95")
        item(pfand, deposit.id, vatB, "0.2500")
        item(pfand, depositReturn.id, vatB, "-0.1000")
        // A legacy bill: the employee tip still a 0 % VAT row, so nothing sits outside the rows.
        bill("8.00", employee = anna, tips = "1.00", vat = listOf((vatA to rateA) to "8.00", (vatB to rateB) to "1.00"), tenders = listOf(cash to "9.00"))
        // Storno pair: the cancelled original and its Storno Beleg.
        val original = bill("7.00", deletingReason = "S-1 : falsch gebucht")
        bill("-7.00", tenders = listOf(cash to "-7.00"), vat = listOf((vatA to rateA) to "-7.00"), deletedBillId = original, deletingReason = "falsch gebucht")
        // Zahlartwechsel: original by cash, Storno, Neubuchung by card.
        val rebooked = bill("5.00", deletingReason = "S-2 : Zahlartwechsel")
        bill(
            "-5.00",
            tenders = listOf(cash to "-5.00"),
            vat = listOf((vatA to rateA) to "-5.00"),
            deletedBillId = rebooked,
            stornoReason = StornoReason.ZAHLARTWECHSEL,
            deletingReason = "Zahlartwechsel",
        )
        bill("5.00", tenders = listOf(card to "5.00"), rebooksBillId = rebooked)
        // Training bill.
        bill("30.00", isTraining = true)

        // Receivables: an original opened on account, its clearing in cash, a clearing whose invoice names no
        // original, and a clearing paid by card only.
        val opened = bill("23.00", tenders = listOf(onAccount.id to "23.00"))

        fun invoice(original: Long?) =
            rows.salesInvoice(
                shopId = shop,
                revenueOrigin = RevenueOrigin.POS_RECEIVABLE,
                status = SalesInvoiceStatus.ISSUED,
                buyerName = "Catering Nord GmbH",
                issueDate = now,
                serviceDate = now,
                billId = original,
            )
        bill("23.00", vat = emptyList(), clearsSalesInvoiceId = invoice(opened))
        bill("11.00", vat = emptyList(), clearsSalesInvoiceId = invoice(null))
        bill("4.00", vat = emptyList(), tenders = listOf(card to "4.00"), clearsSalesInvoiceId = invoice(null))

        seed.completeAndFree(tws)
    }

    /** Two closings made by hand, after the period: a legacy one (adminTip = the admin's summary tip) and a current one. */
    private fun seedHandMadeClosings(): List<Long> {
        val seed = db.seed
        val rows = db.fiscalRows
        val shop = seed.firstShop().shopId
        val admin = seed.employeeByUsername("admin").id
        val anna = fixture.waiters.getValue("anna")
        return listOf(BigDecimal("2.5000"), BigDecimal.ZERO).mapIndexed { i, adminTip ->
            val zBon = rows.zBonFullDay(shop, admin, nummer = 100L + i)
            rows.updateZBon(zBon, "admin_tip_revenue" to adminTip)
            seed.write {
                val summaries = seed.repository<ZBonSummaryRepository>()
                summaries.insertEmployeeSummary(NewEmployeeZBonSummary(zBon, admin, BigDecimal("2.5000"), BigDecimal("40.0000"), currentTimeStamp()))
                summaries.insertEmployeeSummary(NewEmployeeZBonSummary(zBon, anna, BigDecimal("1.2500"), BigDecimal("20.0000"), currentTimeStamp()))
            }
            zBon
        }
    }
}
