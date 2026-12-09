package org.example.project.features.zBon

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.linesOf
import org.example.project.testutils.seed.closing.receivableTender
import org.example.project.testutils.seed.zbon.ZBonServiceDay
import org.example.project.testutils.seed.zbon.headersWhere
import org.example.project.utils.NonTaxableTipCarrier
import org.example.project.utils.formatter.TimeProvider
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.registerTimeProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The daily-close `CASH_SALE` aggregate is bookkeeping over sales each bill already signed as its
 * own Kassenbeleg, so it creates no TSE transaction (AEAO zu § 146a Nr. 1.11.2; spec
 * 2026-10-09-zbon-close-anywhere). The row stays for the running balance (Kassensturzfähigkeit) and
 * carries `NOT_APPLICABLE`. Cash movements of a closing (here the Kassendifferenz) still sign.
 *
 * Driven through the real `ZBonServiceImpl.createReport`, captured at [TseSignProvider.quickSign]
 * (the `testApp` harness runs TSE DISABLED, where nothing reaches a provider).
 */
@DisplayName("Z-Bon aggregate is unsigned; closing movements still sign")
@Tag("testdb")
class ZBonAggregateUnsignedTest {
    private val DEV = "test-device"

    private val day = ZBonServiceDay(DEV, namedTill = false)
    private val db get() = day.db
    private val service get() = day.service
    private val admin get() = day.admin.toString()

    /** Every (processType, processData, clientId) handed to the TSE, in signing order. */
    private val signed get() = day.signed

    /** The receivable tenders [addTwoCashClearedReceivables] opens, read back by its assertions. */
    private var tenderAId = 0L
    private var tenderBId = 0L

    @Test
    fun `a plain closing signs nothing and stores the aggregate NOT_APPLICABLE`() {
        runBlocking { service.createReport(admin, DEV) }

        assertTrue(signed.isEmpty(), "no TSE transaction for a closing without cash movements: $signed")
        val aggregate = aggregate()
        assertEquals(TseSigningStatus.NOT_APPLICABLE, aggregate.tseSigningStatus)
        assertNull(aggregate.tseTransactionId)
    }

    @Test
    fun `the aggregate's lines still sum to its header`() {
        runBlocking { service.createReport(admin, DEV) }
        val aggregate = aggregate()
        assertEquals(
            0,
            db.seed
                .linesOf(aggregate.id)
                .sumOf { it.vorzBetrag }
                .compareTo(aggregate.totalAmount),
        )
        assertEquals(0, BigDecimal("119.00").compareTo(aggregate.totalAmount))
    }

    /**
     * The 201 reply carries the closing's `created_at` and `end_time` as the clock gave them, not as the column stored
     * them (PostgreSQL keeps microseconds): base replied from the closing it held in memory. The clock here ends every
     * reading in 789 nanoseconds, which no microsecond column can hold.
     */
    @Test
    fun `the reply carries the closing's timestamps at the clock's precision`() {
        val readings = mutableListOf<LocalDateTime>()
        registerTimeProvider(
            object : TimeProvider by TimeProvider.SYSTEM_DEFAULT {
                override fun now(): LocalDateTime {
                    val now = TimeProvider.SYSTEM_DEFAULT.now()
                    val subMicro = LocalDateTime(now.date, LocalTime(now.hour, now.minute, now.second, now.nanosecond / 1000 * 1000 + 789))
                    return subMicro.also { readings += it }
                }
            },
        )
        try {
            val reply = runBlocking { service.createReport(admin, DEV) }

            assertTrue(reply.createdAt in readings.map { it.toString() }, "created_at ${reply.createdAt} is a clock reading")
            assertTrue(reply.endTime in readings.map { it.toString() }, "end_time ${reply.endTime} is a clock reading")
            assertTrue(reply.createdAt.endsWith("789") && reply.endTime.endsWith("789"), "${reply.createdAt} / ${reply.endTime}")
            assertTrue(LocalDateTime.parse(reply.endTime) > LocalDateTime.parse(reply.createdAt), "end_time is the sweep's, read later")
        } finally {
            registerTimeProvider(TimeProvider.SYSTEM_DEFAULT)
        }
    }

    @Test
    fun `a counted closing signs exactly the Kassendifferenz, under the calling till`() {
        runBlocking { service.createReport(admin, DEV, countedAmount = "118.00") }
        assertEquals(listOf("client-1"), signed.map { it.third }, "one signature, the difference, by the till: $signed")
    }

    /**
     * The same day with a 6.00 TrinkgeldAN on the cash bill. The aggregate is no longer signed, so
     * only the line model is pinned: the tip is its own `TE:Trinkgeld (AN)` EMPLOYEE_TIP line at
     * rate "0" and carries the whole tip.
     */
    @Test
    fun `a tipped aggregate carries the employee tip as an EMPLOYEE_TIP line at rate 0`() {
        tipTheCashBillForAnEmployee()

        runBlocking { service.createReport(admin, DEV) }

        assertTrue(signed.isEmpty(), "the aggregate is not signed, tipped or not: $signed")
        run {
            val entry = aggregate()
            val tipLine = db.seed.linesOf(entry.id).single { it.belegtext == "TE:Trinkgeld (AN)" }
            assertEquals(KassenbuchLineKind.EMPLOYEE_TIP, tipLine.kind, "the Z-Bon tip line is an EMPLOYEE_TIP line")
            assertEquals("0", tipLine.ustSatz, "the tip line is rated \"0\"")
            assertEquals(0, BigDecimal("6.00").compareTo(tipLine.vorzBetrag), "the tip line carries the whole tip")
        }
    }

    /**
     * Two receivables opened under DIFFERENT tenders and cleared in cash on one day: the aggregate
     * carries ONE settlement line per tender, each naming the tender that OPENED its receivable (the
     * export resolves the contra account from it), rate-less, and the lines still sum to the header.
     */
    @Test
    fun `two cash-cleared receivables split per tender`() {
        addTwoCashClearedReceivables()

        runBlocking { service.createReport(admin, DEV) }

        assertTrue(signed.isEmpty(), "the aggregate is not signed: $signed")

        run {
            val entry = aggregate()
            val lines = db.seed.linesOf(entry.id)
            val settlements = lines.filter { it.kind == KassenbuchLineKind.RECEIVABLE_SETTLEMENT }

            assertEquals(
                2,
                settlements.size,
                "one settlement line per receivable tender; got ${lines.map { it.belegtext to it.vorzBetrag }}",
            )
            assertTrue(
                settlements.all { it.ustSatz == null },
                "a Forderungsausgleich is rate-less BY DESIGN — a rate would re-book revenue the " +
                    "invoice already booked AND change the exported DSFinV-K bytes; got ${settlements.map { it.ustSatz }}",
            )
            assertEquals(
                setOf(tenderAId, tenderBId),
                settlements.mapNotNull { it.paymentTypeId }.toSet(),
                "each line must name the tender that OPENED its receivable, or the export cannot " +
                    "resolve its contra account and refuses the whole period",
            )
            assertEquals(
                0,
                lines.sumOf { it.vorzBetrag }.compareTo(entry.totalAmount),
                "the aggregate's lines must still sum to its header (${entry.totalAmount}); got " +
                    "${lines.map { it.belegtext to it.vorzBetrag }}",
            )
        }
    }

    /**
     * Opens two receivables under two different `createsReceivable` tenders and clears both in cash,
     * on top of the base fixture's cash and card sales.
     *
     * Each original is an ordinary 19 % sale settled auf Rechnung, so it contributes turnover AND a
     * `NON_CASH_PAYMENT` opening leg — the very leg whose `mapping.paymentTypes` cell the clearing
     * must later clear. Both bills are left unattributed so this closing sweeps them.
     *
     * The clearings use their own cash tender rather than the fixture's: cash identity is irrelevant
     * to the split (clearings group by the OPENING tender), so a separate one keeps this helper
     * self-contained. The two receivable tenders are created with their flag (the H2 test created them and then set
     * `createsReceivable`).
     */
    private fun addTwoCashClearedReceivables() {
        val tenderA = db.seed.receivableTender("Auf Rechnung A").id
        val tenderB = db.seed.receivableTender("Auf Rechnung B").id
        val clearingCash = db.seed.paymentType(name = "Bar Ausgleich", isCash = true).id
        val vat19 = db.seed.defaultVatRates().first()
        tenderAId = tenderA
        tenderBId = tenderB
        val now = currentTimeStamp()

        fun openAndClear(
            tender: Long,
            gross: String,
            net: String,
            vatAmount: String,
            tag: String,
        ) {
            val original = day.bill("ZBAGG-OPEN-$tag", gross)
            db.fiscalRows.billVatDetail(original, vat19, BigDecimal(vatAmount), BigDecimal(net), BigDecimal(gross))
            // The leg that makes this a receivable — what the derivation reads back.
            day.pay(original, tender, gross, createsReceivable = true)

            val invoice =
                db.fiscalRows.salesInvoice(
                    shopId = day.shop,
                    revenueOrigin = RevenueOrigin.POS_RECEIVABLE,
                    status = SalesInvoiceStatus.ISSUED,
                    buyerName = "Catering $tag GmbH",
                    issueDate = now,
                    serviceDate = now,
                    billId = original,
                )

            val clearing =
                db.fiscalRows.bill(
                    employeeId = day.admin,
                    tableSessionId = day.sessionId,
                    billNumber = "ZBAGG-CLR-$tag",
                    billAmount = BigDecimal(gross),
                    paidAmount = BigDecimal(gross),
                    tips = BigDecimal.ZERO,
                    startTime = now,
                    endTime = now,
                    clearsSalesInvoiceId = invoice,
                )
            day.pay(clearing, clearingCash, gross, createsReceivable = false)
        }

        openAndClear(tenderA, gross = "50.00", net = "42.02", vatAmount = "7.98", tag = "A")
        openAndClear(tenderB, gross = "30.00", net = "25.21", vatAmount = "4.79", tag = "B")
    }

    /**
     * Turns the fixture's cash bill into a post-P1.1 EMPLOYEE-tipped one: 6.00 of tip on top of
     * 119.00 of taxable turnover, all 125.00 tendered in cash, with NO 0 % VAT row — the shape
     * `BillServiceImpl` has produced since P1.1. `ZBonEmployeeTipLineTest` is the witness that the
     * real `createBill` produces it; this class hand-seeds because it captures the signed payload
     * through the service's own TSE provider.
     *
     * The bill moves to a MANAGER because `BillRepositoryImpl` derives TrinkgeldAN for a non-ADMIN
     * closer and TrinkgeldAG for an ADMIN: an admin-closed TrinkgeldAN bill is not a shape production
     * can reach, and it would also divert the tip into `report.adminTip`.
     */
    private fun tipTheCashBillForAnEmployee() {
        val manager = db.seed.manager(employeeNumber = "ZBAGG_MGR", username = "zbagg_mgr").id
        val bill = day.cashBillId
        db.fiscalRows.updateBill(
            bill,
            "employee_id" to manager,
            "tip_recipient" to TipRecipient.EMPLOYEE,
            "tips" to BigDecimal("6.00"),
            "paid_amount" to BigDecimal("125.00"),
        )
        check(db.seed.rows.update("payment", mapOf("amount" to BigDecimal("125.00")), mapOf("bill_id" to bill)) == 1L) { "the cash bill has one payment" }

        // Fixture guard: without it the test could pass vacuously through the carrier's
        // pre-upgrade branch, which returns ZERO when the VAT rows already sum to paidAmount.
        val vatTotals = db.sql.rows("SELECT total_amount FROM bill_vat_detail WHERE bill_id = ?", bill).map { it["total_amount"] as BigDecimal }
        assertEquals(
            0,
            BigDecimal("6.00").compareTo(NonTaxableTipCarrier.outsideVatDetails(TipRecipient.EMPLOYEE, BigDecimal("6.00"), BigDecimal("125.00"), vatTotals)),
            "the tip must sit OUTSIDE the VAT breakdown, or this is a pre-P1.1 bill and the " +
                "0-rate line under test is never built",
        )
    }

    /** The closing's aggregate entry (its only one). */
    private fun aggregate(): KassenbuchHeaderRecord = db.headersWhere("is_zbon_aggregate = TRUE").single()

    // ---------------------------------------------------------------- fixtures

    @BeforeEach
    fun setup() = day.open()

    @AfterEach
    fun teardown() = day.close()
}
