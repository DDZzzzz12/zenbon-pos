package org.example.project.features.zBon.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.domain.service.BillInvoiceLink
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.kassenbuch.data.service.CashBookTransferServiceImpl
import org.example.project.features.kassenbuch.data.service.CashCountDifference
import org.example.project.features.kassenbuch.data.service.ClosingCashCountBooker
import org.example.project.features.kassenbuch.data.service.ClosingTipPayoutBooker
import org.example.project.features.kassenbuch.data.service.ClosingTopUp
import org.example.project.features.kassenbuch.data.service.EmployeeTipPayoutEntry
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.zBon.domain.CashScope
import org.example.project.features.zBon.domain.ClosingAggregateLines
import org.example.project.features.zBon.domain.ClosingCashTransfer
import org.example.project.features.zBon.domain.ClosingKassenbuchBuckets
import org.example.project.features.zBon.domain.ClosingLedgerSimulation
import org.example.project.features.zBon.domain.ClosingTaxGroups
import org.example.project.features.zBon.domain.DrawerCashDerivation
import org.example.project.features.zBon.domain.OpenBusinessCheck
import org.example.project.features.zBon.domain.OpenPeriodTips
import org.example.project.features.zBon.domain.ZBonPeriodOverlapException
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.features.zBon.mapper.zBonDisplayName
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.toMoneyMessageString
import java.math.BigDecimal
import java.util.UUID

/**
 * Forecasts the Eigenbelege a Z-Bon closing books inside itself, from reads alone (lead ruling 6, (A″)): the closing
 * renders them before its locked transaction, and re-derives the forecast in that transaction before its first insert
 * to bind what it rendered.
 *
 * [forecast] reads only what exists before the closing, in the closing's order: the closer, the shop, the fiscal book
 * (read-only, never created here), the next Z-Nr and the period, the period's bills with their VAT details and
 * payments, the Pfand, the VAT rates, the top-up's source book, the payout recipients and the daily Geldtransit's
 * target. It then simulates the closing's own writes in memory ([ClosingLedgerSimulation]): the aggregate (the fiscal
 * book's next number, its total the sum of [ClosingAggregateLines]), the top-up (the source's number, then the
 * fiscal's), each cash payout, the count (its expected drawer the simulated fiscal balance) and the Geldtransit (its
 * amount over the read unswept fiscal entries plus the simulated ones). The count's expected drawer equals what the
 * booker reads, `currentBalance(shop, fiscal)`, because at that point the newest entry of the fiscal book is always
 * this closing's own: the shop filter cannot pick an older row.
 *
 * Every figure goes through the function the closing's writers call (the transfer legs' [CashBookTransferServiceImpl.PlannedLegs],
 * [EmployeeTipPayoutEntry.eigenbeleg], [CashCountDifference.eigenbeleg] and the two booker descriptions, the
 * aggregate's lines, the bucketing, the transfer rule), never a second spelling.
 *
 * [ClosingEigenbelegForecast.Refused] where the snapshot refuses the closing for certain, by the closing's own check:
 * closer or shop missing, nothing to close, an overlapping period, the balance gate, payouts beyond the open tips, no
 * tip line to pay them from, a missing or fiscal top-up source, a missing payout recipient. Only there (sound): the
 * refusals it does not decide (the table release, the signer, the Kassenminus guards, the transfer legs' book checks)
 * yield a forecast that is rendered, and the closing refuses in its transaction as it always did.
 *
 * Non-suspend; it runs in the caller's transaction and never writes. Open only for [adjusted], the tests' seam.
 */
open class ClosingEigenbelegForecaster(
    private val employees: EmployeeRepository,
    private val shops: ShopInfoRepository,
    private val cashBooks: CashBookRecordRepository,
    private val zBonRecords: ZBonRecordRepository,
    private val closingRows: ZBonClosingRows,
    private val drawer: DrawerCashDerivation,
    private val openBusiness: OpenBusinessCheck,
    private val kassenbuch: KassenbuchRecordRepository,
    private val invoices: BillInvoiceLink,
) {
    private val openPeriodTips = OpenPeriodTips(drawer, employees)

    /** The closing's in-closing Eigenbelege at booking instant [at], or [ClosingEigenbelegForecast.Refused]. */
    internal fun forecast(
        request: ClosingRequest,
        at: LocalDateTime,
    ): ClosingEigenbelegForecast = adjusted(derive(request, at))

    /** Applied to every forecast: the identity. A test overrides it to observe or alter what the closing compares. */
    protected open fun adjusted(forecast: ClosingEigenbelegForecast): ClosingEigenbelegForecast = forecast

    /** Shop [shopId]'s fiscal book, read-only: null when the shop has none yet (`fiscalBookFor` would create it). */
    fun fiscalBookOf(shopId: Long): CashBookRecord? = cashBooks.fiscalOf(shopId)

    /**
     * The balance gate: the fiscal books' last locked entry must carry closing [zbonNummer] − 1's `closing_balance`;
     * returns that balance (the new closing's opening balance), or refuses with 400 `VALIDATION_FAILED`. The closing's
     * and the forecast's one check. Selected by id alone and over the fiscal books only: see the closing.
     */
    fun requireBalanceContinues(zbonNummer: Long): BigDecimal {
        val lastKassenEntry = kassenbuch.lastLockedInBooks(cashBooks.fiscalIds())
        val currentKassenBalance = lastKassenEntry?.currentBalance ?: BigDecimal.ZERO
        val lastClosingBalance = zBonRecords.byNummer(zbonNummer - 1L)?.closingBalance ?: BigDecimal.ZERO
        if (currentKassenBalance.compareTo(lastClosingBalance) != 0) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.BadRequest,
                "Kassenbuch balance mismatch - last closing balance: ${lastClosingBalance.toMoneyMessageString()}, " +
                    "current kassenbuch balance: ${currentKassenBalance.toMoneyMessageString()}",
            )
        }
        return lastClosingBalance
    }

    private fun derive(
        request: ClosingRequest,
        at: LocalDateTime,
    ): ClosingEigenbelegForecast {
        val closer = employees.getEmployeeById(UUID.fromString(request.employeeId)) ?: return ClosingEigenbelegForecast.Refused
        val shop = shops.first() ?: return ClosingEigenbelegForecast.Refused
        val fiscalBook =
            checkNotNull(fiscalBookOf(shop.shopId)) {
                "shop ${shop.shopId} has no fiscal book; the closing creates it before forecasting its Eigenbelege"
            }
        if (!openBusiness.hasOpenBusiness(CashScope.FISCAL_ONLY)) return ClosingEigenbelegForecast.Refused
        val start = refusedOrNull { closingRows.opening.periodStartOf(shop.shopId) } ?: return ClosingEigenbelegForecast.Refused
        val zbonNummer = closingRows.opening.nextNummer(shop.shopId)
        refusedOrNull { requireBalanceContinues(zbonNummer) } ?: return ClosingEigenbelegForecast.Refused

        val plan = request.payoutPlan
        val activeBills = drawer.activeBills(drawer.unclosedBills(start).filterNot { it.isTraining })
        val vatDetailsByBill = drawer.vatDetailsByBill(activeBills)
        val paymentsByBill = drawer.paymentsByBill(activeBills)
        refusedOrNull { plan.requireWithin(openPeriodTips.of(activeBills, paymentsByBill)) } ?: return ClosingEigenbelegForecast.Refused

        val takings = drawer.derive(activeBills, vatDetailsByBill, paymentsByBill, invoices::originalBillIdOfClearing)
        val lines =
            ClosingAggregateLines.of(
                ClosingTaxGroups.of(activeBills, vatDetailsByBill),
                closingRows.vats.findAll(),
                closingRows.pfandByRate(activeBills.map { it.id }),
                takings,
            )
        refusedOrNull { ClosingAggregateLines.requirePayableTips(lines, !plan.isEmpty, zbonNummer) }
            ?: return ClosingEigenbelegForecast.Refused

        val topUp = request.closingTopUp
        val source = topUp?.let { refusedOrNull { it.sourceIn(cashBooks) } ?: return ClosingEigenbelegForecast.Refused }
        val recipients =
            plan.cashPayouts.map { payout ->
                refusedOrNull { ClosingTipPayoutBooker.recipientOf(employees, payout) } ?: return ClosingEigenbelegForecast.Refused
            }
        plan.bankPayrollSettlements.forEach { payout ->
            refusedOrNull { ClosingTipPayoutBooker.recipientOf(employees, payout) } ?: return ClosingEigenbelegForecast.Refused
        }
        val target =
            request.configuredTransferTargetId
                ?.takeIf { request.transferConfigured }
                ?.let(cashBooks::findById)
                ?.takeIf(ClosingCashTransfer::isUsableTarget)

        val ledger = ledgerOf(at, listOfNotNull(fiscalBook.id, source?.id, target?.id))
        val belegDatum = ClosingLedgerSimulation.belegDatumOf(at)
        val contents = mutableListOf<EigenbelegContent>()
        val fiscal = fiscalBook.id

        // The aggregate: the fiscal book's first number of the closing, its total the sum of its lines.
        ledger.next(fiscal)
        ledger.book(fiscal, KassenbuchEntryType.CASH_SALE, lines.fold(BigDecimal.ZERO) { sum, line -> sum + BigDecimal(line.vorzBetrag) })

        if (topUp != null && source != null) {
            val legs =
                CashBookTransferServiceImpl.PlannedLegs(
                    fromBook = source,
                    toBook = fiscalBook,
                    amount = topUp.amount,
                    belegDatum = belegDatum,
                    employeeId = closer.id,
                    note = ClosingTopUp.noteOf(zbonNummer),
                    outBelegNr = ledger.next(source.id),
                    inBelegNr = ledger.next(fiscal),
                )
            contents += legs.outContent
            contents += legs.inContent
            ledger.book(source.id, KassenbuchEntryType.CASH_TRANSFER_OUT, topUp.amount.negate())
            ledger.book(fiscal, KassenbuchEntryType.CASH_TRANSFER_IN, topUp.amount)
        }

        plan.cashPayouts.zip(recipients).forEach { (payout, recipient) ->
            contents +=
                EmployeeTipPayoutEntry.eigenbeleg(
                    belegNr = ledger.next(fiscal),
                    belegDatum = belegDatum,
                    amount = payout.amount,
                    description = ClosingTipPayoutBooker.descriptionOf(recipient.zBonDisplayName(), zbonNummer),
                    operatorId = closer.id,
                )
            ledger.book(fiscal, EmployeeTipPayoutEntry.entryType, payout.amount.negate())
        }

        val topUpAmount = topUp?.amount ?: BigDecimal.ZERO
        request.counted?.let { counted ->
            val expected = ledger.balance(fiscal)
            val difference = counted - expected
            if (difference.signum() == 0) return@let
            val count = ClosingCashCountBooker.Count(counted, takings.netCashAmount, plan.cashTotal, topUpAmount)
            contents +=
                CashCountDifference.eigenbeleg(
                    belegNr = ledger.next(fiscal),
                    belegDatum = belegDatum,
                    difference = difference,
                    description = ClosingCashCountBooker.descriptionOf(count, expected, belegDatum),
                    operatorId = closer.id,
                )
            ledger.book(fiscal, CashCountDifference.entryType(difference), difference)
        }

        if (target != null) {
            val unswept = kassenbuch.unsweptInBooks(cashBooks.fiscalIds()).map { it.entryType to it.totalAmount }
            val amount =
                ClosingCashTransfer.amount(
                    ClosingCashTransfer.Inputs(
                        cashTakings = ClosingKassenbuchBuckets.of(unswept + ledger.entriesOf(fiscal)).revenues,
                        cashTipPayouts = plan.cashTotal,
                        topUp = topUpAmount,
                        drawerBalance = ledger.balance(fiscal),
                    ),
                )
            if (amount.signum() > 0) {
                val legs =
                    CashBookTransferServiceImpl.PlannedLegs(
                        fromBook = fiscalBook,
                        toBook = target,
                        amount = amount,
                        belegDatum = belegDatum,
                        employeeId = closer.id,
                        note = ClosingCashTransfer.noteOf(zbonNummer),
                        outBelegNr = ledger.next(fiscal),
                        inBelegNr = ledger.next(target.id),
                    )
                contents += legs.outContent
                contents += legs.inContent
            }
        }
        return ClosingEigenbelegForecast.Contents(contents)
    }

    /** Each touched book's month series at [at] and its balance, read once. */
    private fun ledgerOf(
        at: LocalDateTime,
        bookIds: List<Long>,
    ): ClosingLedgerSimulation {
        val prefix = ClosingLedgerSimulation.prefixOf(at)
        val books =
            bookIds.distinct().associateWith { id ->
                ClosingLedgerSimulation.Book(series = kassenbuch.belegNrsInSeries(id, prefix), balance = kassenbuch.lastBalanceInBook(id))
            }
        return ClosingLedgerSimulation(at, books)
    }

    /**
     * [check]'s result, or null when it refuses with the closing's own refusal ([PosException], or the period overlap).
     * Nothing else is caught: an SQL failure ends the forecast as it is.
     */
    private fun <T : Any> refusedOrNull(check: () -> T): T? =
        try {
            check()
        } catch (e: PosException) {
            null
        } catch (e: ZBonPeriodOverlapException) {
            null
        }
}
