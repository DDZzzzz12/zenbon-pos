package org.example.project.features.monthlyclose.data.service

import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.TimezoneConfig
import org.example.project.core.domain.dto.monthlyclose.MonthlyCloseDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.setting.DatevAutoCadence
import org.example.project.core.domain.enums.setting.DatevExportCadence
import org.example.project.db.Transactor
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.features.kassenbuch.mapper.toKassenbuchEntryResponseDto
import org.example.project.features.monthlyclose.data.service.checks.BillsOutsideZBonCheck
import org.example.project.features.monthlyclose.data.service.checks.CashMovementsDocumentedCheck
import org.example.project.features.monthlyclose.data.service.checks.ChainIntegrityCheck
import org.example.project.features.monthlyclose.data.service.checks.DatevExportedCheck
import org.example.project.features.monthlyclose.data.service.checks.OpenBillsCheck
import org.example.project.features.monthlyclose.data.service.checks.PossibleDoubleSignCheck
import org.example.project.features.monthlyclose.data.service.checks.SimulatedSignatureCheck
import org.example.project.features.monthlyclose.data.service.checks.TseTanrContinuityCheck
import org.example.project.features.monthlyclose.data.service.checks.UnsignedTseCheck
import org.example.project.features.monthlyclose.data.service.checks.VatConsistencyCheck
import org.example.project.features.monthlyclose.domain.model.MonthlyCloseDailyFinancials
import org.example.project.features.monthlyclose.domain.model.MonthlyCloseFinancialOverview
import org.example.project.features.monthlyclose.domain.service.MonthlyCloseDatevStatus
import org.example.project.features.monthlyclose.domain.service.MonthlyCloseFinancials
import org.example.project.features.monthlyclose.domain.service.MonthlyCloseService
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.zBon.domain.ZBonOwnerTipRule
import org.example.project.features.zBon.domain.ZBonRevenueRule
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.features.zBon.domain.repository.ZBonSummaryRepository
import org.example.project.utils.formatter.toDecimalString
import java.util.UUID
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Computes month-over-month (or period-over-period) delta percentage.
 *
 * Returns a signed string such as "+25.00" or "-8.50".
 * Returns null when:
 *   - [prev] is null (comparison disabled)
 *   - either value is unparseable as a decimal
 *   - [prev] is zero (division by zero)
 */
@OptIn(ExperimentalTime::class)
internal fun computeDeltaPercent(
    curr: String,
    prev: String?,
): String? {
    if (prev == null) return null
    val c = curr.toBigDecimalOrNull() ?: return null
    val p = prev.toBigDecimalOrNull() ?: return null
    if (p.signum() == 0) return null
    val pct =
        c
            .subtract(p)
            .divide(p, 4, java.math.RoundingMode.HALF_UP)
            .multiply(java.math.BigDecimal(100))
    val scaled = pct.setScale(2, java.math.RoundingMode.HALF_UP)
    return (if (pct.signum() >= 0) "+" else "") + scaled.toPlainString()
}

/**
 * The Monatsabschluss. Reads closings, bills and their summaries as records: the Z-Bon roll-up in one `tx.run`, the
 * five database checks together in another (the default isolation, READ COMMITTED: each statement sees what was
 * committed when it ran; SQLite: serializable regardless), the possible-double-sign check outside any transaction
 * (its audit service opens its own).
 */
@OptIn(ExperimentalTime::class)
class MonthlyCloseServiceImpl(
    private val financials: MonthlyCloseFinancials,
    private val zBons: ZBonRecordRepository,
    private val summaries: ZBonSummaryRepository,
    private val billRepository: BillRepository,
    private val employees: EmployeeRepository,
    private val paymentTypes: PaymentTypeRepository,
    private val tx: Transactor,
    private val kassenbuchService: KassenbuchService,
    private val datevStatus: MonthlyCloseDatevStatus,
    private val chainIntegrityCheck: ChainIntegrityCheck,
    private val billsOutsideZBonCheck: BillsOutsideZBonCheck,
    private val vatConsistencyCheck: VatConsistencyCheck,
    private val openBillsCheck: OpenBillsCheck,
    private val unsignedTseCheck: UnsignedTseCheck,
    private val possibleDoubleSignCheck: PossibleDoubleSignCheck,
    private val tseTanrContinuityCheck: TseTanrContinuityCheck,
    private val simulatedSignatureCheck: SimulatedSignatureCheck,
    private val cashMovementsDocumentedCheck: CashMovementsDocumentedCheck,
    private val datevExportedCheck: DatevExportedCheck,
    private val configManager: IShopConfigurationManager,
) : MonthlyCloseService {
    override suspend fun getMonthlyClose(
        periodStart: LocalDateTime,
        periodEnd: LocalDateTime,
        employeeId: String,
        comparePreviousPeriod: Boolean,
        cadence: DatevExportCadence,
    ): MonthlyCloseDto.MonthlyCloseResponseDto {
        val startLdt: LocalDateTime = periodStart
        val endLdt: LocalDateTime = periodEnd

        // Shop-wide by definition (route capability MONTHLY_CLOSE): the port reads every employee's
        // bills, never only the requester's (E2E-2026-09-18 #9).
        val financial = financials.overview(startLdt, endLdt, employeeId)

        // Optional previous-period comparison
        val (prevFinancial, prevStart, prevEnd) =
            if (comparePreviousPeriod) {
                val (ps, pe) = previousPeriodFor(startLdt, endLdt)
                val prev = financials.overview(ps, pe, employeeId)
                Triple(prev, ps, pe)
            } else {
                Triple(null, null, null)
            }

        val kassenbuchRollup = buildKassenbuchRollup(startLdt, endLdt)
        val kpis = buildKpis(financial, prevFinancial, kassenbuchRollup.closingBalance)

        val zBonRollup = buildZBonRollup(startLdt, endLdt)

        // AUTO-only logs drive the checklist coverage check; all-source logs drive the UI display.
        val autoExportLogs = datevStatus.autoExportLogs(startLdt, endLdt)
        val allExportLogs = datevStatus.allExportLogs(startLdt, endLdt)

        // The database checks read independent data: one transaction under the default isolation (READ COMMITTED,
        // so not one snapshot; each check's statements see what was committed when they ran; SQLite: serializable
        // regardless). The pure-data checks run on the already-loaded roll-up and financials.
        val (openBillsItem, unsignedTseItem, simulatedSignatureItem, cashDocumentedItem, tanrContinuityItem) =
            tx.run {
                listOf(
                    openBillsCheck.run(startLdt, endLdt),
                    unsignedTseCheck.run(startLdt, endLdt),
                    // 2026-09-18 finding #1: SIGNED status with a simulated signature — invisible to all_tse_signed.
                    simulatedSignatureCheck.run(startLdt, endLdt),
                    cashMovementsDocumentedCheck.run(startLdt, endLdt),
                    // The TANR register: numbers the device issued that the POS cannot account for.
                    tseTanrContinuityCheck.run(startLdt, endLdt),
                )
            }
        // M7: a lost TSE response may have produced a second signature for a Vorgang. Outside any
        // transaction: the audit service opens its own.
        val possibleDoubleSignItem = possibleDoubleSignCheck.run(startLdt, endLdt)

        val checklist: List<MonthlyCloseDto.ChecklistItemDto> =
            listOf(
                chainIntegrityCheck.run(zBonRollup),
                billsOutsideZBonCheck.run(zBonRollup),
                vatConsistencyCheck.run(financial, zBonRollup),
                openBillsItem,
                unsignedTseItem,
                simulatedSignatureItem,
                possibleDoubleSignItem,
                tanrContinuityItem,
                cashDocumentedItem,
                datevExportedCheck.run(startLdt, endLdt, cadence, autoExportLogs, apLedgerRequired(startLdt, endLdt)),
            )

        val exportStatus = buildExportStatus(startLdt, endLdt, allExportLogs)

        return MonthlyCloseDto.MonthlyCloseResponseDto(
            periodStart = startLdt.toString(),
            periodEnd = endLdt.toString(),
            kpis = kpis,
            previousPeriodStart = prevStart?.toString(),
            previousPeriodEnd = prevEnd?.toString(),
            vatBreakdown = financial.vatBreakdown,
            paymentBreakdown = financial.paymentMethodBreakdown,
            zBonRollup = zBonRollup,
            kassenbuchRollup = kassenbuchRollup,
            checklist = checklist,
            exportStatus = exportStatus,
            currency = financial.currency,
        )
    }

    // ---------------------------------------------------------------------------
    // Task 12 — Export status builder
    // ---------------------------------------------------------------------------

    private fun buildExportStatus(
        start: LocalDateTime,
        end: LocalDateTime,
        logs: List<org.example.project.core.domain.dto.datevexportlog.DatevExportLogDto>,
    ): MonthlyCloseDto.ExportStatusDto {
        val coveredFully: (String) -> Boolean = { type ->
            logs.any { log ->
                log.exportType == type &&
                    LocalDateTime.parse(log.periodStart) <= start &&
                    LocalDateTime.parse(log.periodEnd) >= end
            }
        }
        val kassenbuch = coveredFully("KASSENBUCH")
        val ap = coveredFully("AP_LEDGER")
        val badge =
            when {
                kassenbuch && ap -> MonthlyCloseDto.ExportBadgeStatus.EXPORTED
                logs.isEmpty() -> MonthlyCloseDto.ExportBadgeStatus.NOT_EXPORTED
                else -> MonthlyCloseDto.ExportBadgeStatus.PARTIAL
            }
        return MonthlyCloseDto.ExportStatusDto(
            badgeStatus = badge,
            lastExportedAt = logs.maxByOrNull { it.exportedAt }?.exportedAt,
            log = logs.sortedByDescending { it.exportedAt },
        )
    }

    // ---------------------------------------------------------------------------
    // Task 10 — KPI builder + previous-period helper
    // ---------------------------------------------------------------------------

    /**
     * Computes the previous period of the same duration as [start]..[end].
     * Uses Instant briefly for duration arithmetic (LocalDateTime has no toEpochMs),
     * then converts back to LocalDateTime via the shop timezone.
     */
    internal fun previousPeriodFor(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Pair<LocalDateTime, LocalDateTime> {
        val tz = TimezoneConfig.getApplicationTimeZone()
        // Duration-only Instant detour — not persisted or shipped on the wire
        val durationMs = end.toInstant(tz).toEpochMilliseconds() - start.toInstant(tz).toEpochMilliseconds()
        val prevEnd = start
        val prevStart =
            Instant
                .fromEpochMilliseconds(start.toInstant(tz).toEpochMilliseconds() - durationMs)
                .toLocalDateTime(tz)
        return prevStart to prevEnd
    }

    /**
     * AP_LEDGER is required only when the AP auto-export is on and the period holds creditor
     * invoices. "Has invoices" is asked of the AP export's own statistics query, with the export's
     * default Kassenbuch-link exclusion, so it can never disagree with what that export would write
     * (E2E-2026-09-18 #10).
     */
    private suspend fun apLedgerRequired(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Boolean {
        if (configManager.getDatevApLedgerCadence() == DatevAutoCadence.OFF) return false
        // The AP export takes inclusive ISO dates; a period ending exactly at midnight ends the day before.
        val lastDay = if (end.hour == 0 && end.minute == 0 && end.second == 0) end.date.minus(DatePeriod(days = 1)) else end.date
        return datevStatus.apInvoiceCount(start.date.toString(), lastDay.toString()) > 0
    }

    internal fun buildKpis(
        financial: MonthlyCloseFinancialOverview,
        previous: MonthlyCloseFinancialOverview?,
        kassenbuchClosing: String,
    ): List<MonthlyCloseDto.KpiMetricDto> {
        val daily = financial.dailySummary.entries.sortedBy { it.key }

        fun seriesFor(extract: (MonthlyCloseDailyFinancials) -> String): List<String> = daily.map { extract(it.value) }

        return listOf(
            // Bill-derived (Σ paid revenue), also for closed periods — deliberately NOT Σ stored
            // totalPosRevenue: a pre-1.1.0 closing's stored Umsatz still holds its promotions, which
            // its own Netto + MwSt and payments do not (ZBonRevenueRule). The Z-Bon roll-up shows the
            // stored figure and the difference beside it (admin18 NOTE-21).
            MonthlyCloseDto.KpiMetricDto(
                key = "grossRevenue",
                value = financial.grossRevenue,
                dailySeries = seriesFor { it.grossRevenue },
                previousValue = previous?.grossRevenue,
                deltaPercent = computeDeltaPercent(financial.grossRevenue, previous?.grossRevenue),
            ),
            MonthlyCloseDto.KpiMetricDto(
                key = "netRevenue",
                value = financial.netRevenue,
                dailySeries = seriesFor { it.netRevenue },
                previousValue = previous?.netRevenue,
                deltaPercent = computeDeltaPercent(financial.netRevenue, previous?.netRevenue),
            ),
            MonthlyCloseDto.KpiMetricDto(
                key = "vatTotal",
                value =
                    financial.vatBreakdown.values
                        .sumOf { it.vatAmount.toBigDecimal() }
                        .toPlainString(),
                dailySeries = seriesFor { it.vatAmount },
                previousValue =
                    previous
                        ?.vatBreakdown
                        ?.values
                        ?.sumOf { it.vatAmount.toBigDecimal() }
                        ?.toPlainString(),
                deltaPercent = null, // computed client-side or left null per plan
            ),
            MonthlyCloseDto.KpiMetricDto(
                key = "billCount",
                value = daily.sumOf { it.value.transactionCount }.toString(),
                dailySeries = seriesFor { it.transactionCount.toString() },
                previousValue =
                    previous
                        ?.dailySummary
                        ?.values
                        ?.sumOf { it.transactionCount }
                        ?.toString(),
                deltaPercent = null,
            ),
            // Money handed back: Stornos WITHOUT the Zahlartwechsel ones (refundingStornoOp), whose
            // sale is booked again at once. The Z-Bon roll-up's `refunds` is the stored fiscal Storno
            // total incl. them, with `rebookStornos` as its "davon Zahlartwechsel", so
            // roll-up refunds − rebookStornos is this figure (admin18 NOTE-20).
            MonthlyCloseDto.KpiMetricDto(
                key = "refunds",
                value = financial.totalRefunds,
                dailySeries = emptyList(),
                previousValue = previous?.totalRefunds,
                deltaPercent = computeDeltaPercent(financial.totalRefunds, previous?.totalRefunds),
            ),
            MonthlyCloseDto.KpiMetricDto(
                key = "tips",
                value = financial.totalTips,
                dailySeries = emptyList(),
                previousValue = previous?.totalTips,
                deltaPercent = computeDeltaPercent(financial.totalTips, previous?.totalTips),
            ),
            MonthlyCloseDto.KpiMetricDto(
                key = "kassenbuchClosing",
                // The fiscal Ladenkasse's balance at period end — not cashFlow.closingBalance, which is
                // the window's cash takings and never a drawer balance (E2E-2026-09-18 #9).
                value = kassenbuchClosing,
                dailySeries = emptyList(),
                previousValue = null,
                deltaPercent = null,
            ),
        )
    }

    // ---------------------------------------------------------------------------
    // Task 11 — ZBon roll-up + chain-gap detection
    // ---------------------------------------------------------------------------

    private suspend fun buildZBonRollup(
        start: LocalDateTime,
        end: LocalDateTime,
    ): MonthlyCloseDto.ZBonRollupDto =
        tx.run {
            val closings = zBons.closedIn(start, end)
            val billsByZBon = billRepository.byZBons(closings.map { it.id }).groupBy { it.zbonId }
            // Name by id of every payment type, read once and only when a closing has a payment summary.
            val names = lazy { paymentTypes.getAllPaymentTypes(includeInactive = true).associate { it.id to it.name } }
            val roles = mutableMapOf<UUID, EmployeeRole>()
            val roleOf: (UUID) -> EmployeeRole = { id -> roles.getOrPut(id) { roleOfEmployee(id) } }
            val rows = closings.map { z -> rollupRow(z, billsByZBon[z.id].orEmpty(), names, roleOf) }
            MonthlyCloseDto.ZBonRollupDto(rows = rows, totals = rollupTotals(rows, start, end), chainGaps = chainGaps(closings, start, end))
        }

    /** One closing's roll-up row. Requires the caller's transaction (it reads the closing's summaries). */
    private fun rollupRow(
        z: ZBonRecord,
        bills: List<BillRecord>,
        paymentTypeNames: Lazy<Map<Long, String>>,
        roleOf: (UUID) -> EmployeeRole,
    ): MonthlyCloseDto.ZBonRollupRowDto {
        val taxGroups = summaries.taxGroupsOf(z.id)
        val employeeSummaries = summaries.employeeSummariesOf(z.id)
        val grossRevenue = z.totalPosRevenue
        // The stored Umsatz is the fiscal record and is shown as stored. Beside it, what
        // the closing's own bills give under today's rule: a pre-1.1.0 closing kept its
        // promotions inside totalPosRevenue (ZBonRevenueRule), so the two differ there by
        // exactly those promotions, and the bill-derived Umsatz tile agrees with the
        // second figure, not the first (admin18 NOTE-21).
        val revenueFromBills = ZBonRevenueRule.posRevenueOf(bills)
        // netRevenue = sum of net amounts across all VAT groups
        val netRevenue = taxGroups.sumOf { it.netAmount }
        val vatTotal = taxGroups.sumOf { it.vatAmount }
        val paymentTotals =
            summaries.paymentSummariesOf(z.id).map { ps ->
                PaymentDto.PaymentSummary(
                    amount = ps.amount.toDecimalString(),
                    paymentTypeDE = paymentTypeNames.value.getValue(ps.paymentTypeId),
                )
            }

        // Every tip of the closing: the employee summaries carry the employee tips and
        // adminTip the owner tip. A legacy closing's ADMIN summaries ALSO carried the
        // owner tip, so adding adminTip there would count it twice (ZBonOwnerTipRule).
        val summaryTips = employeeSummaries.sumOf { it.tips }
        val legacyClosing = ZBonOwnerTipRule.isLegacyClosing(z, employeeSummaries, roleOf)
        val totalTips = if (legacyClosing) summaryTips else summaryTips + z.adminTipRevenue

        return MonthlyCloseDto.ZBonRollupRowDto(
            zBonId = z.id,
            zBonNumber = z.zbonNummer.toString(),
            startTime = z.startTime.toString(),
            endTime = z.endTime.toString(),
            grossRevenue = grossRevenue.toDecimalString(),
            netRevenue = netRevenue.toDecimalString(),
            vatTotal = vatTotal.toDecimalString(),
            tips = totalTips.toDecimalString(),
            refunds = z.refundAmount.toDecimalString(),
            cancellations = z.cancelledAmount.toDecimalString(),
            paymentMethodTotals = paymentTotals,
            rebookStornos = z.rebookStornoAmount.toDecimalString(),
            revenueFromBills = revenueFromBills.toDecimalString(),
            storedRevenueDifference = (grossRevenue - revenueFromBills).toDecimalString(),
        )
    }

    private fun rollupTotals(
        rows: List<MonthlyCloseDto.ZBonRollupRowDto>,
        start: LocalDateTime,
        end: LocalDateTime,
    ): MonthlyCloseDto.ZBonRollupRowDto =
        MonthlyCloseDto.ZBonRollupRowDto(
            zBonId = 0L,
            zBonNumber = "TOTAL",
            startTime = start.toString(),
            endTime = end.toString(),
            grossRevenue = rows.sumOf { it.grossRevenue.toBigDecimal() }.toDecimalString(),
            netRevenue = rows.sumOf { it.netRevenue.toBigDecimal() }.toDecimalString(),
            vatTotal = rows.sumOf { it.vatTotal.toBigDecimal() }.toDecimalString(),
            tips = rows.sumOf { it.tips.toBigDecimal() }.toDecimalString(),
            refunds = rows.sumOf { it.refunds.toBigDecimal() }.toDecimalString(),
            cancellations = rows.sumOf { it.cancellations.toBigDecimal() }.toDecimalString(),
            paymentMethodTotals = emptyList(),
            rebookStornos = rows.sumOf { it.rebookStornos.toBigDecimal() }.toDecimalString(),
            revenueFromBills = rows.sumOf { it.revenueFromBills.toBigDecimal() }.toDecimalString(),
            storedRevenueDifference = rows.sumOf { it.storedRevenueDifference.toBigDecimal() }.toDecimalString(),
        )

    /**
     * The boundary gap before the first of [closings] (from the closing that ended last before [start]) and every
     * internal gap between adjacent closings. Requires the caller's transaction.
     */
    private fun chainGaps(
        closings: List<ZBonRecord>,
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<MonthlyCloseDto.ZBonChainGapDto> {
        val gaps = mutableListOf<MonthlyCloseDto.ZBonChainGapDto>()
        val priorZ = zBons.lastClosedBefore(start)
        val firstSortedStartTime = closings.firstOrNull()?.startTime

        // Boundary gap: prior Z-Bon exists but its end < first Z-Bon's start (or period start)
        val boundaryGapEnd = firstSortedStartTime ?: end
        if (priorZ == null || priorZ.endTime < boundaryGapEnd) {
            val gapStart = priorZ?.endTime ?: start
            if (gapStart < boundaryGapEnd) {
                val hasBills = billRepository.existsClosedBillsBetween(gapStart, boundaryGapEnd)
                gaps +=
                    MonthlyCloseDto.ZBonChainGapDto(
                        afterZBonId = priorZ?.id,
                        gapStart = gapStart.toString(),
                        gapEnd = boundaryGapEnd.toString(),
                        hasBillsInGap = hasBills,
                    )
            }
        }

        // Internal gaps: adjacent Z-Bon pairs where curr.startTime > prev.endTime
        for (i in 1 until closings.size) {
            val prev = closings[i - 1]
            val curr = closings[i]
            if (curr.startTime > prev.endTime) {
                val hasBills = billRepository.existsClosedBillsBetween(prev.endTime, curr.startTime)
                gaps +=
                    MonthlyCloseDto.ZBonChainGapDto(
                        afterZBonId = prev.id,
                        gapStart = prev.endTime.toString(),
                        gapEnd = curr.startTime.toString(),
                        hasBillsInGap = hasBills,
                    )
            }
        }
        return gaps
    }

    /** The role of summary employee [id]; the foreign key makes the row exist, so a miss is a 500. */
    private fun roleOfEmployee(id: UUID): EmployeeRole = employees.getEmployeeById(id)?.role ?: error("Employee $id of a Z-Bon summary not found")

    // ---------------------------------------------------------------------------
    // Task 11 — Kassenbuch roll-up
    // ---------------------------------------------------------------------------

    private suspend fun buildKassenbuchRollup(
        start: LocalDateTime,
        end: LocalDateTime,
    ): MonthlyCloseDto.KassenbuchRollupDto {
        // The fiscal Ladenkasse only: the Tresor and other books are not the till's cash, and a
        // balance is per book, never across books (E2E-2026-09-18 #9).
        val openingBalance = kassenbuchService.getFiscalBookBalanceAt(start)
        val closingBalance = kassenbuchService.getFiscalBookBalanceAt(end)
        val headers = kassenbuchService.findFiscalBookEntriesInWindow(start, end)

        // Pure mapping of the loaded views: no query, so no transaction.
        val groups =
            headers
                .groupBy { it.header.entryType }
                .map { (entryType, headerList) ->
                    val subtotal = headerList.sumOf { it.header.totalAmount }
                    val entryDtos = headerList.map { it.toKassenbuchEntryResponseDto() }
                    MonthlyCloseDto.KassenbuchRollupGroupDto(
                        entryType = entryType.name,
                        subtotal = subtotal.toDecimalString(),
                        entries = entryDtos,
                    )
                }.sortedBy { it.entryType }

        return MonthlyCloseDto.KassenbuchRollupDto(
            openingBalance = openingBalance.toDecimalString(),
            closingBalance = closingBalance.toDecimalString(),
            groups = groups,
        )
    }
}
