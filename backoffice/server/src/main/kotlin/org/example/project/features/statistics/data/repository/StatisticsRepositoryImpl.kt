/**
 * Implementation of StatisticsRepository over the shared `Statistics.sq` queries (`:ecr-sqldelight`).
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.statistics.data.repository

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import org.example.project.core.domain.dto.ApiResponseDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.statistics.PaymentMethodSummaryDto
import org.example.project.core.domain.dto.statistics.StatisticsDto
import org.example.project.core.domain.dto.statistics.VatSummaryDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.PaymentsPaidIn
import org.example.project.ecr.db.WindowBillFigures
import org.example.project.ecr.db.WindowBills
import org.example.project.ecr.db.WindowPayments
import org.example.project.features.bill.domain.service.BillSummaries
import org.example.project.features.employee.domain.repository.EmployeeInfoRepository
import org.example.project.features.statistics.domain.deltaPercent
import org.example.project.features.statistics.domain.repository.StatisticsRepository
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.money.Decimal
import org.example.project.money.MoneyRounding
import org.example.project.money.sum
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.formatDecimal
import org.example.project.utils.formatter.toBigDecimal
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.readInChunks
import java.math.BigDecimal
import java.util.UUID
import kotlin.math.ceil
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * Statistics repository over [engine]: every read is a row query of `Statistics.sq`, and every money figure is summed
 * here in Kotlin with [Decimal] — never by SQL `SUM`, never in a `Double` — on one code path for SQLite and Postgres
 * (spec §4.5). Runs on the caller's transaction and opens none.
 *
 * The bill window, the Z-Bon attribution and the training/employee filters are the queries'; the bill predicates
 * (active, revenue, receivable clearing, refunding Storno, employee tip) are [StatisticsBillRules].
 */
class StatisticsRepositoryImpl(
    engine: DatabaseEngine,
    private val billSummaries: BillSummaries,
    private val employeeInfos: EmployeeInfoRepository,
) : StatisticsRepository {
    private val queries = EcrDatabases.create(engine.driver).statisticsQueries

    // =========================== ROW READS ===========================

    // The bills of the window (start, end] by Z-Bon attribution — see Statistics.sq for the convention — with the
    // training flag and the optional employee.
    private fun windowBills(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        trainingOnly: Boolean,
        employeeId: UUID?,
    ): List<WindowBills> =
        queries
            .windowBills(startDate, endDate, trainingOnly, employeeId == null, (employeeId ?: NO_EMPLOYEE).toKotlinUuid())
            .executeAsList()

    // The same bill set with the bill figures only, for the sums (overview, trends, financial, reconciliation).
    private fun windowBillFigures(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        trainingOnly: Boolean,
        employeeId: UUID?,
    ): List<WindowBillFigures> =
        queries
            .windowBillFigures(startDate, endDate, trainingOnly, employeeId == null, (employeeId ?: NO_EMPLOYEE).toKotlinUuid())
            .executeAsList()

    private fun windowPayments(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        trainingOnly: Boolean,
        employeeId: UUID?,
    ): List<WindowPayments> =
        queries
            .windowPayments(startDate, endDate, trainingOnly, employeeId == null, (employeeId ?: NO_EMPLOYEE).toKotlinUuid())
            .executeAsList()

    // THE Zahlungsart filter: a bill matches when the tender of the sale it belongs to uses one of [paymentTypes]. A
    // split sale matches each of its methods. A sale and its Storno (deleted_bill_id) match by the sale's tender, so a
    // cancelled sale and its Storno stay side by side under the method that was refunded, and the list's paidAmount
    // sum still nets them to zero. Only the window's own bills and the originals they reverse are asked about.
    private fun List<WindowBills>.paidWith(paymentTypes: List<String>?): List<WindowBills> {
        if (paymentTypes.isNullOrEmpty()) return this
        val candidates = flatMap { listOfNotNull(it.id, it.deleted_bill_id) }
        val paid =
            candidates
                .readInChunks { chunk -> queries.billIdsPaidWith(paymentTypes, chunk).executeAsList() }
                .toSet()
        return filter { it.id in paid || it.deleted_bill_id in paid }
    }

    private fun billsInWindow(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        employeeId: UUID?,
        trainingOnly: Boolean,
        paymentTypes: List<String>?,
    ): List<WindowBills> = windowBills(startDate, endDate, trainingOnly, employeeId).paidWith(paymentTypes)

    // =========================== PAGINATED STATISTICS ===========================

    override fun getSalesOverviewSummary(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        currency: String,
        employeeId: UUID?,
        trainingOnly: Boolean,
    ): StatisticsDto.SalesOverviewResponseDto {
        // Attribute each bill by its Z-Bon's close, not its own timestamp: a session that opens before midnight and
        // closes the next day is fiscally the closing day's business (Statistics.sq, windowBills).
        val bills = windowBillFigures(startDate, endDate, trainingOnly, employeeId)
        // Revenue bills: no Storno, no cancelled original, no receivable clearing — the Z-Bon's Umsatz leaves a
        // clearing out while its Zahlungsarten keep its payment.
        val revenue = bills.filter { StatisticsBillRules.isRevenue(it) }

        // Revenue, not takings: the employee tips inside paidAmount are not turnover. `totalTips` below still reports
        // the full tip — the tip does not disappear, it stops being revenue.
        val totalRevenue = revenue.map { StatisticsBillRules.revenue(it) }.sum()
        // "Rabatte" = manual line discounts + promotion deductions over the same revenue bills — the Z-Bon's own
        // `totalDiscounts` rule. A stornoed original and its Storno drop out, so a reversed sale's promotion is not
        // counted, and a Zahlartwechsel's is counted once, through its Neubuchung.
        val totalDiscounts = revenue.map { it.discount_amount }.sum() + revenue.map { it.promotion_amount }.sum()
        // Σ of the receivable clearings: in the payment breakdown below, not in the revenue above — the Z-Bon's
        // `totalReceivableCleared`, so a client can show why the two differ.
        val receivableCleared = bills.filter { StatisticsBillRules.isReceivableClearing(it) }.map { it.bill_amount }.sum()
        // Storno bills carry negative amounts; negate to get a positive refund total. A Zahlartwechsel Storno refunds
        // nothing — its sale is booked again at once.
        val refundAmount = -bills.filter { StatisticsBillRules.isRefundingStorno(it) }.map { it.paid_amount }.sum()

        val totalSessionCount =
            queries
                .countSessionsStartedIn(
                    start = startDate,
                    end = endDate,
                    training = trainingOnly,
                    anyEmployee = employeeId == null,
                    employeeId = (employeeId ?: NO_EMPLOYEE).toKotlinUuid(),
                    anyCompleted = true,
                    completed = false,
                ).executeAsOne()
                .toInt()

        // The payment breakdown over the active bills (receivable clearings included: the money came in).
        val revenueByPaymentType =
            windowPayments(startDate, endDate, trainingOnly, employeeId)
                .filter { StatisticsBillRules.isActive(it) }
                .groupBy { Triple(it.type_name, it.type_en_name, it.type_ch_name) }
                .toSortedMap(TENDER_ORDER)
                .map { (type, payments) ->
                    PaymentDto.PaymentSummary(
                        amount = formatDecimal(payments.map { it.amount }.sum().toBigDecimal()),
                        paymentCount = payments.size,
                        paymentTypeDE = type.first,
                        paymentTypeEN = type.second,
                        paymentTypeCH = type.third,
                    )
                }

        val canceledAmount = cancellations(startDate, endDate, trainingOnly, employeeId).map { it.final_price }.sum()

        val openItemAmount =
            queries
                .openItemPricesInSessionsStartedIn(
                    start = startDate,
                    end = endDate,
                    training = trainingOnly,
                    anyEmployee = employeeId == null,
                    employeeId = (employeeId ?: NO_EMPLOYEE).toKotlinUuid(),
                ).executeAsList()
                .map { it.final_price }
                .sum()

        return StatisticsDto.SalesOverviewResponseDto(
            period = "$startDate to $endDate",
            totalRevenue = totalRevenue.money(),
            billedRevenue = revenue.map { it.bill_amount }.sum().money(),
            canceledRevenue = canceledAmount.money(),
            refundRevenue = refundAmount.money(),
            openItemAmount = openItemAmount.money(),
            totalDiscounts = totalDiscounts.money(),
            totalTips = revenue.map { it.tips }.sum().money(),
            revenueByPaymentMethod = revenueByPaymentType,
            receivableCleared = receivableCleared.money(),
            // Sale bills, not rows: the Ø Bon both clients and buildComparison derive (totalRevenue /
            // totalBillCount) must divide by sales.
            totalBillCount = revenue.size,
            totalSessionCount = totalSessionCount,
            currency = currency,
        )
    }

    override fun getPaginatedBills(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        employeeId: UUID?,
        page: Int,
        pageSize: Int,
        sort: StatisticsDto.StatisticsSortOption,
        trainingOnly: Boolean,
        paymentTypes: List<String>?,
    ): StatisticsDto.PaginatedBillsResponseDto {
        val bills = billsInWindow(startDate, endDate, employeeId, trainingOnly, paymentTypes)
        // Batched: the page's relation links and current tender load once per page.
        val pageIds = bills.sortedWith(billOrder(sort)).page(page, pageSize).map { it.id }
        return StatisticsDto.PaginatedBillsResponseDto(
            bills = billSummaries.summariesOfIds(pageIds),
            // Cross-page aggregation totals for the aggregation summary card: every receipt of the window.
            totalAmount = bills.map { it.paid_amount }.sum().money(),
            totalTips = bills.map { it.tips }.sum().money(),
            pagination = buildPaginationInfo(page, pageSize, bills.size.toLong()),
        )
    }

    override fun getPaymentRecords(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        employeeId: UUID?,
        page: Int,
        pageSize: Int,
        sort: StatisticsDto.StatisticsSortOption,
        trainingOnly: Boolean,
    ): StatisticsDto.PaginatedPaymentsResponseDto {
        // Payment time within range (not the Z-Bon attribution), training and employee by the payment's bill.
        val payments =
            queries
                .paymentsPaidIn(startDate, endDate, trainingOnly, employeeId == null, (employeeId ?: NO_EMPLOYEE).toKotlinUuid())
                .executeAsList()
        return StatisticsDto.PaginatedPaymentsResponseDto(
            payments = payments.sortedWith(paymentOrder(sort)).page(page, pageSize).map { it.toRecordDto() },
            pagination = buildPaginationInfo(page, pageSize, payments.size.toLong()),
        )
    }

    private fun PaymentsPaidIn.toRecordDto(): StatisticsDto.PaymentRecordDto =
        StatisticsDto.PaymentRecordDto(
            id = id,
            billId = bill_id,
            billNumber = bill_number,
            paymentTypeDE = type_name,
            paymentTypeEN = type_en_name,
            paymentTypeCH = type_ch_name,
            amount = amount.money(),
            currency = currency,
            paymentStatus = PaymentStatus.valueOf(payment_status),
            paymentTime = payment_time.toString(),
            transactionId = transaction_id,
            refundTime = refund_time?.toString(),
        )

    override fun getPaginatedTableCards(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        employeeId: UUID?,
        page: Int,
        pageSize: Int,
        trainingOnly: Boolean,
        paymentTypes: List<String>?,
    ): StatisticsDto.PaginatedTableCardsResponseDto {
        val byTable =
            billsInWindow(startDate, endDate, employeeId, trainingOnly, paymentTypes)
                .groupBy { it.table_id }
                .values
                .sortedWith(compareBy<List<WindowBills>> { it.first().location_sort_order }.thenBy { it.first().table_number })
        val tableCards =
            byTable.page(page, pageSize).map { bills ->
                val table = bills.first()
                StatisticsDto.TableCardDto(
                    tableId = table.table_id,
                    tableNumber = table.table_number,
                    locationTypeName = table.location_name,
                    locationTypeEN = table.location_english_name,
                    locationTypeCH = table.location_chinese_name,
                    locationTypeSortOrder = table.location_sort_order.toInt(),
                    isVirtual = table.location_is_virtual,
                    // Revenue bills only: a receivable clearing shares its original's table session, and netting every
                    // row counted the sale twice — once billed, once collected.
                    totalRevenue = StatisticsBillRules.revenueExcludingEmployeeTips(bills).money(),
                    totalTips = bills.map { it.tips }.sum().money(),
                    totalBillCount = bills.size,
                    sessionCount = bills.map { it.table_session }.distinct().size,
                )
            }
        return StatisticsDto.PaginatedTableCardsResponseDto(
            tableCards = tableCards,
            pagination = buildPaginationInfo(page, pageSize, byTable.size.toLong()),
        )
    }

    override fun getSessionSummariesForTable(
        tableId: Long,
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        employeeId: UUID?,
        trainingOnly: Boolean,
        paymentTypes: List<String>?,
    ): List<StatisticsDto.TableSessionSummaryDto> {
        val sessions =
            billsInWindow(startDate, endDate, employeeId, trainingOnly, paymentTypes)
                .filter { it.table_id == tableId }
                .groupBy { it.table_session }
                .values
                .sortedBy { it.first().session_start_time }
        val orderedBills = sessions.map { bills -> bills.sortedWith(compareBy<WindowBills> { it.end_time }.thenBy { it.id }) }
        // Batched across every session's bills: the relation links load once, not per row.
        val summaries = billSummaries.summariesOfIds(orderedBills.flatten().map { it.id }).associateBy { it.billId }
        return orderedBills.map { bills ->
            val session = bills.first()
            StatisticsDto.TableSessionSummaryDto(
                sessionId = session.table_session,
                startTime = session.session_start_time.toString(),
                endTime = session.session_end_time?.toString(),
                // Revenue bills only — see getPaginatedTableCards.
                revenue = StatisticsBillRules.revenueExcludingEmployeeTips(bills).money(),
                tips = bills.map { it.tips }.sum().money(),
                billCount = bills.size,
                bills = bills.map { summaries.getValue(it.id) },
            )
        }
    }

    override fun getPaginatedEmployeeGroups(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        employeeId: UUID?,
        page: Int,
        pageSize: Int,
        sort: StatisticsDto.StatisticsSortOption,
        trainingOnly: Boolean,
        paymentTypes: List<String>?,
        hrNames: Boolean,
    ): StatisticsDto.PaginatedEmployeeGroupsResponseDto {
        val byEmployee =
            billsInWindow(startDate, endDate, employeeId, trainingOnly, paymentTypes)
                .groupBy { it.employee_id }
                .values
                .sortedBy { it.first().employee_number }
        val pageGroups = byEmployee.page(page, pageSize).map { bills -> bills.sortedWith(billOrder(sort)) }
        // The HR name (first + last) for the page in one query, and only for a caller who may read it; the username
        // label is the fallback, so `displayName` is never blank. Statistics only: nothing signed, booked or exported
        // reads this DTO.
        val names = operatorHrNames(pageGroups.map { it.first().employee_id.toJavaUuid() }, hrNames)
        // Batched across the page's employees: the relation links load once, not per row.
        val summaries = billSummaries.summariesOfIds(pageGroups.flatten().map { it.id }).associateBy { it.billId }
        val employeeGroups =
            pageGroups.map { bills ->
                val operator = bills.first()
                // `employeeName` keeps naming the operator by username (the wire field older clients read); the shared
                // login-less device account gets its own label rather than the raw `terminal-device`.
                val name = TerminalEmployee.displayName(operator.username)
                StatisticsDto.EmployeeGroupDto(
                    employeeNumber = operator.employee_number,
                    employeeName = name,
                    displayName = names[operator.employee_id.toJavaUuid()] ?: name,
                    // Revenue bills only: an employee's Umsatz must not count the receivable clearings they collected.
                    totalRevenue = StatisticsBillRules.revenueExcludingEmployeeTips(bills).money(),
                    totalTips = bills.map { it.tips }.sum().money(),
                    // Sale bills, not rows (E2E-2026-09-18 #20).
                    billCount = bills.count { StatisticsBillRules.isRevenue(it) },
                    bills = bills.map { summaries.getValue(it.id) },
                )
            }
        return StatisticsDto.PaginatedEmployeeGroupsResponseDto(
            employeeGroups = employeeGroups,
            pagination = buildPaginationInfo(page, pageSize, byEmployee.size.toLong()),
        )
    }

    override fun getPaginatedSessions(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        employeeId: UUID?,
        page: Int,
        pageSize: Int,
        trainingOnly: Boolean,
        completed: Boolean?,
        hrNames: Boolean,
    ): StatisticsDto.PaginatedSessionsResponseDto {
        val employee = (employeeId ?: NO_EMPLOYEE).toKotlinUuid()
        val totalItems =
            queries
                .countSessionsStartedIn(startDate, endDate, trainingOnly, employeeId == null, employee, completed == null, completed ?: false)
                .executeAsOne()
        val sessionIds =
            queries
                .pageSessionsStartedIn(
                    start = startDate,
                    end = endDate,
                    training = trainingOnly,
                    anyEmployee = employeeId == null,
                    employeeId = employee,
                    anyCompleted = completed == null,
                    completed = completed ?: false,
                    limit = pageSize.toLong(),
                    offset = page.toLong() * pageSize,
                ).executeAsList()
        return StatisticsDto.PaginatedSessionsResponseDto(
            sessions = sessionIds.map { billSummaries.sessionSummaryOf(it, employeeId, hrNames) },
            pagination = buildPaginationInfo(page, pageSize, totalItems),
        )
    }

    private fun cancellations(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        trainingOnly: Boolean,
        employeeId: UUID?,
    ) = queries
        .cancellationsIn(startDate, endDate, trainingOnly, employeeId == null, (employeeId ?: NO_EMPLOYEE).toKotlinUuid())
        .executeAsList()

    override fun getCanceledItems(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        employeeId: UUID?,
        trainingOnly: Boolean,
        hrNames: Boolean,
    ): StatisticsDto.CanceledItemsResponseDto {
        // One query joining cancellation -> order line -> product/operator (+ the line's bill, if any).
        val rows = cancellations(startDate, endDate, trainingOnly, employeeId)
        val names = operatorHrNames(rows.map { it.user_mapping_id.toJavaUuid() }.toSet(), hrNames)
        val items =
            rows.map { row ->
                val operator = TerminalEmployee.displayName(row.username)
                StatisticsDto.CanceledItemDto(
                    itemName = row.product_name,
                    unitPrice = row.unit_price.money(),
                    quantity = 1,
                    totalAmount = row.final_price.money(),
                    billNumber = row.bill_number ?: "-",
                    employeeName = operator,
                    time = row.created_at.toString(),
                    reason = row.reason ?: "",
                    displayName = names[row.user_mapping_id.toJavaUuid()] ?: operator,
                )
            }
        return StatisticsDto.CanceledItemsResponseDto(
            canceledItems = items,
            totalAmount = rows.map { it.final_price }.sum().money(),
            totalCount = items.size,
        )
    }

    // =========================== OPERATOR NAMES ===========================

    /**
     * The HR first + last name of the operators in [employeeIds], in one query, when [hrNames] says the caller may see
     * them (`EmployeeHrNames.visibleTo`); otherwise empty, so every caller falls back to the username label. The one
     * place the statistics rollups decide this.
     */
    private fun operatorHrNames(
        employeeIds: Collection<UUID>,
        hrNames: Boolean,
    ): Map<UUID, String> = if (hrNames) employeeInfos.displayNamesByEmployeeIds(employeeIds) else emptyMap()

    // =========================== PAGINATION AND ORDER ===========================

    private fun <T> List<T>.page(
        page: Int,
        pageSize: Int,
    ): List<T> = drop(page * pageSize).take(pageSize)

    /**
     * Builds [ApiResponseDto.PaginationInfo] from page parameters and total item count.
     */
    private fun buildPaginationInfo(
        page: Int,
        pageSize: Int,
        totalItems: Long,
    ): ApiResponseDto.PaginationInfo {
        val totalPages = if (totalItems == 0L) 0 else ceil(totalItems.toDouble() / pageSize).toInt()
        return ApiResponseDto.PaginationInfo(
            currentPage = page,
            pageSize = pageSize,
            totalItems = totalItems,
            totalPages = totalPages,
            hasNext = page < totalPages - 1,
            hasPrevious = page > 0,
        )
    }

    /**
     * Order of a bill list, most significant key first.
     *
     * RECENT/OLDEST sort on the **attributed** time — the Z-Bon close the window also uses — so the sort key and the
     * filter key agree. Every bill in one Z-Bon shares that close, so the second key (the bill's own end) restores
     * real chronological order *within* the day; the id is the unique tiebreaker that keeps a page boundary stable.
     * HIGHEST/LOWEST sort on the paid amount (a [Decimal], compared exactly), then the id.
     */
    private fun billOrder(sort: StatisticsDto.StatisticsSortOption): Comparator<WindowBills> =
        when (sort) {
            StatisticsDto.StatisticsSortOption.RECENT ->
                compareByDescending<WindowBills> { StatisticsBillRules.attributedTime(it) }
                    .thenByDescending { it.end_time }
                    .thenByDescending { it.id }
            StatisticsDto.StatisticsSortOption.OLDEST ->
                compareBy<WindowBills> { StatisticsBillRules.attributedTime(it) }.thenBy { it.end_time }.thenBy { it.id }
            StatisticsDto.StatisticsSortOption.HIGHEST -> compareByDescending<WindowBills> { it.paid_amount }.thenByDescending { it.id }
            StatisticsDto.StatisticsSortOption.LOWEST -> compareBy<WindowBills> { it.paid_amount }.thenBy { it.id }
        }

    /** Order of the payment list: by payment time or amount, the id breaking ties in the same direction. */
    private fun paymentOrder(sort: StatisticsDto.StatisticsSortOption): Comparator<PaymentsPaidIn> =
        when (sort) {
            StatisticsDto.StatisticsSortOption.RECENT -> compareByDescending<PaymentsPaidIn> { it.payment_time }.thenByDescending { it.id }
            StatisticsDto.StatisticsSortOption.OLDEST -> compareBy<PaymentsPaidIn> { it.payment_time }.thenBy { it.id }
            StatisticsDto.StatisticsSortOption.HIGHEST -> compareByDescending<PaymentsPaidIn> { it.amount }.thenByDescending { it.id }
            StatisticsDto.StatisticsSortOption.LOWEST -> compareBy<PaymentsPaidIn> { it.amount }.thenBy { it.id }
        }

    override fun getSalesTrends(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        currency: String,
        employeeId: UUID?,
        trainingOnly: Boolean,
    ): StatisticsDto.SalesTrendsResponseDto {
        // The same bill set as getSalesOverviewSummary. The two endpoints feed the same screen — one headline total
        // above a chart of its own parts — so any divergence here produces two numbers that contradict each other.
        val revenue = windowBillFigures(startDate, endDate, trainingOnly, employeeId).filter { StatisticsBillRules.isRevenue(it) }

        // Daily revenue and sale-bill counts, chronological: growthRate ("second half vs first") and
        // bestPerformingDays both read this map in insertion order. ISO day keys sort chronologically.
        val dailyRevenue = LinkedHashMap<String, String>()
        val dailyCounts = LinkedHashMap<String, Int>()
        revenue
            .groupBy { StatisticsBillRules.attributedTime(it).date.toString() }
            .toSortedMap()
            .forEach { (day, bills) ->
                dailyRevenue[day] = bills.map { StatisticsBillRules.revenue(it) }.sum().money()
                dailyCounts[day] = bills.size
            }

        // Hourly revenue. Seed all 24 buckets FIRST: a missing key makes the chart compress its axis and invent a
        // busier day than actually happened. Clock time, not fiscal: a 23:30 bill is hour 23 regardless of its Z-Bon.
        // Only the window is attributed, never the bucket key.
        val hourly = (0..23).associateWithTo(LinkedHashMap()) { Decimal.ZERO }
        revenue.groupBy { it.start_time.hour }.forEach { (hour, bills) -> hourly[hour] = bills.map { StatisticsBillRules.revenue(it) }.sum() }
        val hourlyRevenue = hourly.mapValues { it.value.money() }

        // Weekday pattern, summed from dailyRevenue so it can never disagree with it.
        // DayOfWeek.name yields "MONDAY"; the chart looks up exactly that casing.
        val weeklyPattern =
            dailyRevenue.entries
                .groupBy { LocalDate.parse(it.key).dayOfWeek.name }
                .mapValues { (_, days) ->
                    days.fold(BigDecimal.ZERO) { acc, e -> acc.add(BigDecimal(e.value)) }.toDecimalString()
                }

        val bestPerformingDays =
            dailyRevenue.entries
                .sortedByDescending { BigDecimal(it.value) }
                .take(3)
                .map { it.key }

        // Second half of the window vs the first. Stated explicitly because "growth rate" could equally mean vs the
        // previous period, which PeriodComparisonDto covers instead.
        val ordered = dailyRevenue.values.map { BigDecimal(it) }
        val mid = ordered.size / 2
        val growthRate =
            if (ordered.size < 2) {
                "0.00"
            } else {
                deltaPercent(
                    current = ordered.drop(mid).fold(BigDecimal.ZERO) { acc, v -> acc.add(v) },
                    previous = ordered.take(mid).fold(BigDecimal.ZERO) { acc, v -> acc.add(v) },
                ) ?: "0.00"
            }

        return StatisticsDto.SalesTrendsResponseDto(
            startDate = startDate.toString(),
            endDate = endDate.toString(),
            dailyRevenue = dailyRevenue,
            dailyTransactionCounts = dailyCounts,
            hourlyRevenue = hourlyRevenue,
            growthRate = growthRate,
            bestPerformingDays = bestPerformingDays,
            weeklyPattern = weeklyPattern,
            currency = currency,
        )
    }

    override fun getHourlySalesDistribution(date: LocalDate): Map<Int, String> =
        // Revenue bills only, like every other revenue figure here: a Zahlartwechsel across an hour boundary otherwise
        // left the cancelled original in one hour and its Storno and Neubuchung in the next.
        queries
            .hourlyPayments(date.atTime(0, 0), date.plus(1, DateTimeUnit.DAY).atTime(0, 0))
            .executeAsList()
            .groupBy { it.start_time.hour }
            .toSortedMap()
            .mapValues { (_, payments) -> payments.map { it.amount }.sum().money() }

    // =========================== PRODUCT STATISTICS ===========================

    override fun getBestSellers(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        currency: String,
        limit: Int,
        trainingOnly: Boolean,
    ): StatisticsDto.BestSellersResponseDto {
        // Attributed by the Z-Bon that booked the bill, exactly as the financial overview and the sales trends are,
        // over the revenue bills only (catalogLines): a cancelled original and its Storno both drop out, so a
        // Zahlartwechsel's items count once — on the Neubuchung (admin16 FAIL-4).
        val lines = queries.catalogLines(startDate, endDate, trainingOnly).executeAsList()
        val itemPromotions =
            queries
                .catalogItemPromotions(startDate, endDate, trainingOnly)
                .executeAsList()
                .groupBy { it.product_id }
                .mapValues { (_, rows) -> rows.map { it.deducted_amount }.sum() }

        // Every product sold in the window, revenue net of its item promotions (see getCategoryPerformance for why).
        val products =
            lines
                .groupBy { it.product_id }
                .toSortedMap()
                .map { (productId, productLines) ->
                    val line = productLines.first()
                    val net = productLines.map { it.final_price }.sum() - (itemPromotions[productId] ?: Decimal.ZERO)
                    StatisticsDto.ProductPerformanceDto(
                        productId = productId,
                        productName = line.product_name,
                        categoryName = line.category_name,
                        quantitySold = productLines.size.toLong(),
                        revenue = net.money(),
                        salesPercentage = null,
                        growthRate = null, // set by StatisticsServiceImpl when compare is on
                    )
                }

        return StatisticsDto.BestSellersResponseDto(
            period = "$startDate to $endDate",
            topProductsByQuantity = products.sortedByDescending { it.quantitySold }.take(limit),
            topProductsByRevenue = products.sortedByDescending { BigDecimal(it.revenue) }.take(limit),
            fastestGrowingProducts = emptyList(), // no growth analysis: the compare flag fills growthRate instead
            uniqueProductsSold = products.size,
        )
    }

    override fun getCategoryPerformance(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        currency: String,
        trainingOnly: Boolean,
    ): StatisticsDto.CategoryPerformanceResponseDto {
        // Same lines and attribution as getBestSellers — the categories regroup exactly the product lines shown
        // beside them.
        //
        // The category revenue is what the lines were CHARGED, so the column reconciles with the Umsatz tile
        // (admin17 NOTE-11):
        //   finalPrice  = (unitPrice + extras) × manual discount — what the bill's billAmount sums
        //   − the item promotions granted on the line (bill_promotion rows tied to an order item)
        // A bill-wide promotion belongs to no line and an owner tip belongs to no product, so both are returned once as
        // reconciliation figures. Σ categories − billWidePromotions + ownerTips = Σ(billAmount − promotionAmount) +
        // owner tips, the overview's Umsatz over the same revenue bills.
        val lines = queries.catalogLines(startDate, endDate, trainingOnly).executeAsList()
        val itemPromotions =
            queries
                .catalogItemPromotions(startDate, endDate, trainingOnly)
                .executeAsList()
                .groupBy { it.category_id }
                .mapValues { (_, rows) -> rows.map { it.deducted_amount }.sum() }

        val categoryMetrics =
            lines
                .groupBy { it.category_id }
                .toSortedMap()
                .map { (categoryId, categoryLines) ->
                    val net = categoryLines.map { it.final_price }.sum() - (itemPromotions[categoryId] ?: Decimal.ZERO)
                    StatisticsDto.CategoryMetricsDto(
                        categoryId = categoryId.toInt(),
                        categoryName = categoryLines.first().category_name,
                        productCount = categoryLines.map { it.product_id }.distinct().size,
                        totalQuantitySold = categoryLines.size.toLong(),
                        totalRevenue = net.money(),
                        // The mean list price over the lines, at scale 2 HALF_EVEN: what the former Exposed `avg()` read back.
                        averagePrice =
                            categoryLines
                                .map { it.product_price }
                                .sum()
                                .divide(Decimal.of(categoryLines.size), AVERAGE_PRICE_SCALE, MoneyRounding.HALF_EVEN)
                                .toPlainString(),
                        growthRate = null, // set by StatisticsServiceImpl when compare is on
                    )
                }

        val reconciliation =
            catalogReconciliation(
                bills = windowBillFigures(startDate, endDate, trainingOnly, null).filter { StatisticsBillRules.isRevenue(it) },
                itemPromotionTotal = itemPromotions.values.sum(),
            )
        val categoryTotal = categoryMetrics.fold(BigDecimal.ZERO) { acc, c -> acc + BigDecimal(c.totalRevenue) }

        val mostProfitableCategory = categoryMetrics.maxByOrNull { BigDecimal(it.totalRevenue) }?.categoryName ?: ""
        val fastestGrowingCategory = "" // not computed

        return StatisticsDto.CategoryPerformanceResponseDto(
            period = "$startDate to $endDate",
            categoryMetrics = categoryMetrics,
            mostProfitableCategory = mostProfitableCategory,
            fastestGrowingCategory = fastestGrowingCategory,
            categoryRevenueDistribution = categoryMetrics.associate { it.categoryName to it.totalRevenue },
            billWidePromotions = reconciliation.billWidePromotions.toDecimalString(),
            ownerTips = reconciliation.ownerTips.toDecimalString(),
            reconciledRevenue =
                (categoryTotal - reconciliation.billWidePromotions + reconciliation.ownerTips).toDecimalString(),
        )
    }

    // The two Katalog reconciliation figures over the revenue [bills]: the promotions that are not on a line
    // (Σ promotionAmount − [itemPromotionTotal]), and the owner tips — every tip not kept by an employee, the
    // complement the overview takes out of its revenue.
    private fun catalogReconciliation(
        bills: List<WindowBillFigures>,
        itemPromotionTotal: Decimal,
    ): CatalogReconciliation =
        CatalogReconciliation(
            billWidePromotions = (bills.map { it.promotion_amount }.sum() - itemPromotionTotal).toBigDecimal(),
            ownerTips = (bills.map { it.tips }.sum() - bills.map { StatisticsBillRules.employeeTip(it) }.sum()).toBigDecimal(),
        )

    override fun getExtrasBreakdown(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        currency: String,
        trainingOnly: Boolean,
    ): List<StatisticsDto.ExtraOptionStatDto> {
        // Σ(priceDeltaSnapshot × quantity) per option, over the active bills' lines (the same bill set as the
        // promotions). A scale-4 price times a whole quantity is exact at scale 4, the scale the former Exposed sum
        // read its column type back at (`DecimalColumnType(19, 4)`).
        //
        // Legacy rows (created before the choice-group snapshot system) have optionNameSnapshot = "" and
        // groupNameSnapshot = null, but still carry product_extras_id — so fall back to the live ProductExtras.name
        // for the display name. One option thus merges a legacy and a snapshotted row into one entry.
        val merged = LinkedHashMap<Pair<String, String?>, Pair<Long, Decimal>>()
        queries.extraLines(startDate, endDate, trainingOnly).executeAsList().forEach { row ->
            val key = row.option_name_snapshot.ifBlank { row.extra_name ?: "—" } to row.group_name_snapshot
            val (times, revenue) = merged[key] ?: (0L to Decimal.ZERO)
            val added = row.price_delta_snapshot * Decimal.of(row.quantity)
            merged[key] = (times + row.quantity) to (revenue + added)
        }
        return merged.entries
            .sortedByDescending { it.value.second }
            .map { (key, agg) ->
                StatisticsDto.ExtraOptionStatDto(
                    optionName = key.first,
                    groupName = key.second,
                    timesChosen = agg.first,
                    addedRevenue = agg.second.toPlainString(),
                )
            }
    }

    override fun getPromotionBreakdown(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        currency: String,
        trainingOnly: Boolean,
    ): List<StatisticsDto.PromotionStatDto> =
        // A discount is booked with the bill it was granted on, so it follows that bill's Z-Bon — not `appliedAt` and
        // not the bill's own clock time. Active bills only — the Z-Bon's promotion summary rule and the overview's
        // totalDiscounts (admin16 FAIL-3).
        queries
            .promotionLines(startDate, endDate, trainingOnly)
            .executeAsList()
            .groupBy { listOf(it.promotion_id, it.promotion_name, it.discount_type, it.product_name) }
            .values
            .map { rows -> rows to rows.map { it.deducted_amount }.sum() }
            .sortedByDescending { it.second }
            .map { (rows, totalDeducted) ->
                val row = rows.first()
                StatisticsDto.PromotionStatDto(
                    promotionId = row.promotion_id,
                    name = row.product_name?.let { "${row.promotion_name} ($it)" } ?: row.promotion_name,
                    discountType = row.discount_type,
                    timesApplied = rows.size.toLong(),
                    totalDeducted = totalDeducted.toPlainString(),
                )
            }

    override fun getProductPerformance(
        productId: Long,
        startDate: LocalDate,
        endDate: LocalDate,
    ): StatisticsDto.ProductPerformanceDto {
        // Lines of active, non-training bills whose start falls on [startDate, endDate].
        val lines =
            queries
                .productLines(productId, startDate.atTime(0, 0), endDate.plus(1, DateTimeUnit.DAY).atTime(0, 0))
                .executeAsList()
        val line = lines.firstOrNull() ?: throw IllegalArgumentException("Product not found: $productId")
        return StatisticsDto.ProductPerformanceDto(
            productId = line.product_id,
            productName = line.product_name,
            categoryName = line.category_name,
            quantitySold = lines.size.toLong(),
            revenue = lines.map { it.unit_price }.sum().money(),
            salesPercentage = null,
            growthRate = null, // set by StatisticsServiceImpl when compare is on
        )
    }

    // =========================== FINANCIAL STATISTICS ===========================

    override fun getFinancialOverview(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        currency: String,
        employeeId: UUID?,
        trainingOnly: Boolean,
    ): StatisticsDto.FinancialOverviewResponseDto {
        // ONE bill set for every figure below: the Z-Bon-attributed window, the training flag and the employee. The
        // VAT, daily-VAT, refund and tip figures used to omit the employee filter, so an employee-scoped overview mixed
        // that person's gross with the shop's VAT (E2E-2026-09-18 #9).
        val bills = windowBillFigures(startDate, endDate, trainingOnly, employeeId)
        // Active bills: no Storno, no cancelled original. The takings figures (payment breakdown, cash sales) use
        // them; the revenue figures (gross/net, the daily series and their Ø Bon) additionally leave the receivable
        // clearings out — the money came in, but the turnover arose when the invoice was issued.
        val revenueBills = bills.filter { StatisticsBillRules.isRevenue(it) }
        val payments = windowPayments(startDate, endDate, trainingOnly, employeeId).filter { StatisticsBillRules.isActive(it) }
        val revenuePayments = payments.filter { it.clears_sales_invoice_id == null }

        // Gross revenue: the period's takings less the employee tips inside them. An EMPLOYEE tip (TrinkgeldAN) is
        // non-taxable and is not turnover, so a figure rendered as "Bruttoumsatz" must not contain it: the Z-Bon rollup
        // shown BESIDE this KPI on the Monatsabschluss already excludes it. The tip is a BILL figure and is summed over
        // the bills, once each — summing it over the payment rows would multiply it by the bill's payment count.
        val employeeTips = revenueBills.map { StatisticsBillRules.employeeTip(it) }.sum()
        val grossRevenue = revenuePayments.map { it.amount }.sum().toBigDecimal() - employeeTips.toBigDecimal()

        // The receivable clearings the payment breakdown below holds and grossRevenue does not.
        val receivableCleared = bills.filter { StatisticsBillRules.isReceivableClearing(it) }.map { it.bill_amount }.sum()

        val vatRows =
            queries
                .windowVatDetails(startDate, endDate, trainingOnly, employeeId == null, (employeeId ?: NO_EMPLOYEE).toKotlinUuid())
                .executeAsList()
                .filter { it.deleted_bill_id == null && it.deleting_reason == null }
        val vatBreakdown =
            vatRows
                .groupBy { it.vat_class to it.vat_rate }
                .toSortedMap(compareBy<Pair<String, Decimal>> { it.first }.thenBy { it.second })
                .entries
                .associate { (key, rows) ->
                    val (vatClass, vatRate) = key
                    vatClass to
                        VatSummaryDto(
                            vatRate = (vatRate.toBigDecimal() * BigDecimal(100)).toInt().toString(), // Convert to percentage
                            netAmount = rows.map { it.net_amount }.sum().money(),
                            vatAmount = rows.map { it.vat_amount }.sum().money(),
                            totalAmount = rows.map { it.total_amount }.sum().money(),
                            transactionCount = rows.map { it.bill_id }.distinct().size,
                        )
                }

        // Net revenue (total minus VAT)
        val totalVatAmount = vatBreakdown.values.sumOf { it.vatAmount.toBigDecimal() }
        val netRevenue = grossRevenue - totalVatAmount

        // Payment method breakdown. The "Anteil" percentages are the share each method takes of the total takings,
        // apportioned with the largest-remainder method so they sum to EXACTLY 100.00. `name` is unique, so the two
        // translation columns (display only) cannot split or merge a group.
        val paymentRows =
            payments
                .groupBy { Triple(it.type_name, it.type_en_name, it.type_ch_name) }
                .toSortedMap(TENDER_ORDER)
                .map { (type, rows) ->
                    FinancialPaymentRow(
                        name = type.first,
                        enName = type.second,
                        chName = type.third,
                        totalAmount = rows.map { it.amount }.sum().toBigDecimal(),
                        transactionCount = rows.size,
                    )
                }
        val paymentPercents = largestRemainderPercents(paymentRows.map { it.totalAmount })
        val paymentMethodBreakdown =
            paymentRows
                .mapIndexed { i, (paymentMethod, enName, chName, totalAmount, transactionCount) ->
                    paymentMethod to
                        PaymentMethodSummaryDto(
                            paymentMethod = paymentMethod,
                            paymentMethodEN = enName,
                            paymentMethodCH = chName,
                            totalAmount = totalAmount.toDecimalString(),
                            transactionCount = transactionCount,
                            revenuePercentage = paymentPercents[i].toDecimalString(),
                            averageTransactionValue = averageOf(totalAmount, transactionCount).toDecimalString(),
                        )
                }.toMap()

        // Cash takings in the window, by the tender's is_cash flag. This is takings, not a drawer balance — the
        // Monatsabschluss reads the fiscal cash book for that.
        val cashSales = payments.filter { it.is_cash }.map { it.amount }.sum()

        val cashFlow =
            StatisticsDto.CashFlowDto(
                openingBalance = "0.00", // Would need additional tracking table for opening balance
                cashSales = cashSales.money(),
                cashRefunds = "0.00", // Would need refund tracking
                expenses = "0.00", // Would need expense tracking
                closingBalance = cashSales.money(),
                netCashFlow = "0.00", // Simplified calculation
            )

        // The daily series, by the bill's own start date: the same employee-tip correction and the sale-bill count per
        // day. `MonthlyCloseServiceImpl` renders it as the "Bruttoumsatz" KPI's own sparkline, and Σ(daily) must stay
        // equal to the headline.
        val revenueBillsByDate = revenueBills.groupBy { it.start_time.date }
        val vatByDate = vatRows.groupBy { it.bill_start_time.date }
        val dailyFinancialSummary =
            revenuePayments
                .groupBy { it.bill_start_time.date }
                .toSortedMap()
                .entries
                .associate { (date, dayPayments) ->
                    val dayBills = revenueBillsByDate[date].orEmpty()
                    val dailyGrossRevenue =
                        dayPayments.map { it.amount }.sum().toBigDecimal() -
                            dayBills.map { StatisticsBillRules.employeeTip(it) }.sum().toBigDecimal()
                    val transactionCount = dayBills.size
                    val dailyVatAmount =
                        vatByDate[date]
                            .orEmpty()
                            .map { it.vat_amount }
                            .sum()
                            .toBigDecimal()
                    date.toString() to
                        StatisticsDto.DailyFinancialDto(
                            date = date.toString(),
                            grossRevenue = dailyGrossRevenue.toDecimalString(),
                            netRevenue = (dailyGrossRevenue - dailyVatAmount).toDecimalString(),
                            transactionCount = transactionCount,
                            vatAmount = dailyVatAmount.toDecimalString(),
                            averageTransactionValue = averageOf(dailyGrossRevenue, transactionCount).toDecimalString(),
                        )
                }

        // Storno bills carry negative paidAmount; negate to display a positive refund total. A Zahlartwechsel Storno
        // refunds nothing — its sale is booked again at once.
        val totalRefunds = -bills.filter { StatisticsBillRules.isRefundingStorno(it) }.map { it.paid_amount }.sum()
        val totalTips = bills.filter { StatisticsBillRules.isActive(it) }.map { it.tips }.sum()

        return StatisticsDto.FinancialOverviewResponseDto(
            period = "$startDate to $endDate",
            currency = currency,
            grossRevenue = grossRevenue.toDecimalString(),
            netRevenue = netRevenue.toDecimalString(),
            totalRefunds = totalRefunds.money(),
            totalTips = totalTips.money(),
            vatBreakdown = vatBreakdown,
            paymentMethodBreakdown = paymentMethodBreakdown,
            receivableCleared = receivableCleared.money(),
            cashFlow = cashFlow,
            dailyFinancialSummary = dailyFinancialSummary,
        )
    }

    private fun averageOf(
        total: BigDecimal,
        count: Int,
    ): BigDecimal = if (count > 0) total / BigDecimal(count) else BigDecimal.ZERO

    override fun getDataDateRange(): Pair<LocalDate, LocalDate> {
        val currentDate = currentTimeStamp().date
        val minDate = queries.firstBillStart().executeAsOneOrNull()?.date
        val maxDate = queries.lastBillStart().executeAsOneOrNull()?.date
        return Pair(minDate ?: currentDate, maxDate ?: currentDate)
    }

    fun LocalDate.startOfWeek(firstDayOfWeek: DayOfWeek = DayOfWeek.MONDAY): LocalDate {
        val diff = (dayOfWeek.isoDayNumber - firstDayOfWeek.isoDayNumber + 7) % 7
        return this.minus(diff, DateTimeUnit.DAY)
    }

    fun LocalDate.startOfMonth(): LocalDate = LocalDate(year, month, 1)

    private companion object {
        /** Placeholder for the employee parameter while :anyEmployee is set; the query ignores it. */
        val NO_EMPLOYEE: UUID = UUID(0, 0)

        /**
         * Tender groups in the order the former `GROUP BY name, en_name, ch_name` returned them:
         * by the (unique) German name. The monthly-close golden pins this order, and the largest-remainder shares
         * hand a leftover basis point by it.
         */
        val TENDER_ORDER: Comparator<Triple<String, String?, String?>> = compareBy { it.first }

        /** Scale of a category's mean list price (the former Exposed `avg()`'s default scale). */
        const val AVERAGE_PRICE_SCALE = 2
    }
}

/** A money figure as the wire carries it: 2 decimals, HALF_UP (`toDecimalString`). */
private fun Decimal.money(): String = toBigDecimal().toDecimalString()

private fun Decimal.toBigDecimal(): BigDecimal = BigDecimal(toPlainString())

/**
 * 2-dp percentage shares of a whole that sum to EXACTLY 100.00, via the largest-remainder method.
 * Independent per-row 2-dp rounding drifts a payment mix to 99.99 / 100.01; this floors every share
 * to basis points, then hands the leftover basis points to the largest fractional remainders so the
 * total lands on 100.00 exactly. Empty input → empty; a non-positive total → all "0.00". Results are
 * 2-dp BigDecimals in input order.
 */
internal fun largestRemainderPercents(amounts: List<BigDecimal>): List<BigDecimal> {
    val zero2 = BigDecimal.ZERO.setScale(2)
    val total = amounts.fold(BigDecimal.ZERO) { acc, a -> acc + a }
    if (amounts.isEmpty() || total.signum() <= 0) return amounts.map { zero2 }
    // Work in basis points (out of 10000 == 2-dp percent).
    val exact =
        amounts.map {
            it.multiply(BigDecimal(10000)).divide(total, 6, java.math.RoundingMode.HALF_UP)
        }
    val bp = exact.map { it.setScale(0, java.math.RoundingMode.FLOOR).toInt() }.toMutableList()
    var leftover = 10000 - bp.sum()
    val byRemainder = exact.indices.sortedByDescending { exact[it].subtract(BigDecimal(bp[it])) }
    var i = 0
    while (leftover > 0 && byRemainder.isNotEmpty()) {
        bp[byRemainder[i % byRemainder.size]] += 1
        leftover--
        i++
    }
    return bp.map { BigDecimal(it).divide(BigDecimal(100), 2, java.math.RoundingMode.HALF_UP) }
}
