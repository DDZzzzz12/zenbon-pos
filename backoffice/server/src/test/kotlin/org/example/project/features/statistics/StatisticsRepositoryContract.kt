package org.example.project.features.statistics

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.employee.EmployeeDto
import org.example.project.core.domain.dto.statistics.StatisticsDto.StatisticsSortOption
import org.example.project.core.domain.dto.table.TableSessionDto
import org.example.project.db.DatabaseEngine
import org.example.project.features.bill.domain.service.BillSummaries
import org.example.project.features.employee.domain.repository.EmployeeInfoRepository
import org.example.project.features.statistics.data.repository.StatisticsRepositoryImpl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Behaviour [StatisticsRepositoryImpl] must show on every engine, over the shared `Statistics.sq` queries: the Z-Bon
 * attribution window, the training and employee filters, the active / revenue / receivable-clearing / refund split,
 * the employee-tip correction, the Zahlungsart filter, the sort orders and every money figure — summed in Kotlin, so
 * SQLite's text decimals and Postgres' numerics must give the same strings.
 *
 * Subclasses supply a fresh, empty database with the ecr schema through [newEngine]. One fixed day of trading is
 * seeded per test (see [seed]); every read runs inside the engine's own transaction, as the service runs it.
 */
abstract class StatisticsRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: StatisticsRepositoryImpl
    private val sessionSummaryCalls = mutableListOf<Pair<Long, UUID?>>()

    private val start = LocalDate(2026, 9, 1).atTime(0, 0, 0)
    private val end = LocalDate(2026, 9, 30).atTime(23, 59, 59)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = StatisticsRepositoryImpl(engine, RecordingSummaries(), hrNames(mapOf(ANNA to "Anna Arndt")))
        write { seed() }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> read(block: () -> T): T = runBlocking { engine.transactor.run(block = block) }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    @Test
    fun `the overview splits revenue, takings, clearings and refunds over the attributed window`() {
        val overview = read { repository.getSalesOverviewSummary(start, end, "EUR") }

        assertEquals("31.00", overview.totalRevenue, "22 + 11 paid on the revenue bills, less the 2.00 employee tip")
        assertEquals("30.00", overview.billedRevenue)
        assertEquals("3.00", overview.totalTips)
        assertEquals("1.50", overview.totalDiscounts, "discount 1.00 + promotion 0.50")
        assertEquals("7.00", overview.receivableCleared)
        assertEquals("5.00", overview.refundRevenue)
        assertEquals("4.50", overview.canceledRevenue)
        assertEquals("3.00", overview.openItemAmount)
        assertEquals(2, overview.totalBillCount)
        assertEquals(2, overview.totalSessionCount, "the training session is not counted")
        assertEquals(
            mapOf("BAR" to ("19.00" to 2), "EC" to ("21.00" to 2)),
            overview.revenueByPaymentMethod.associate { it.paymentTypeDE to (it.amount to it.paymentCount) },
            "takings of the active bills, the clearing's included",
        )
    }

    @Test
    fun `the overview of one employee and of the training bills`() {
        val bert = read { repository.getSalesOverviewSummary(start, end, "EUR", employeeId = BERT) }
        assertEquals("11.00", bert.totalRevenue)
        assertEquals(1, bert.totalBillCount)
        assertEquals(1, bert.totalSessionCount)

        val training = read { repository.getSalesOverviewSummary(start, end, "EUR", trainingOnly = true) }
        assertEquals("99.00", training.totalRevenue)
        assertEquals(1, training.totalSessionCount)
    }

    @Test
    fun `a Z-Bon closing exactly at the window start belongs to the window before, and a Zahlartwechsel refunds nothing`() {
        write {
            exec("INSERT INTO zbon (zbon_id, end_time) VALUES (3, '2026-09-01T00:00:00.000000')")
            bill(8, ANNA, 1, "4.0000", "4.0000", "0.0000", start = at(9, 0), end = at(9, 0), extra = "zbon_id = 3")
            bill(
                9,
                ANNA,
                1,
                "-1.0000",
                "-1.0000",
                "0.0000",
                start = at(13, 0),
                end = at(13, 0),
                extra = "deleted_bill_id = 6, storno_reason = 'ZAHLARTWECHSEL'",
            )
        }
        val september = read { repository.getSalesOverviewSummary(start, end, "EUR") }
        assertEquals(2, september.totalBillCount, "bill 8 is August's: the window start is exclusive")
        assertEquals("5.00", september.refundRevenue, "the Zahlartwechsel Storno refunds nothing")
        assertEquals("5.00", read { repository.getFinancialOverview(start, end, "EUR") }.totalRefunds)

        val august = read { repository.getSalesOverviewSummary(LocalDate(2026, 8, 31).atTime(0, 0), start, "EUR") }
        assertEquals("5.00", august.billedRevenue, "bill 6 (1.00) and bill 8 (4.00), inclusive end")
    }

    @Test
    fun `the bill list sorts by attributed time and by exact amount, and totals every receipt`() {
        val recent = read { repository.getPaginatedBills(start, end, sort = StatisticsSortOption.RECENT) }
        assertEquals(listOf(1L, 5L, 2L, 4L, 3L), recent.bills.map { it.billId }, "bill 1's Z-Bon closes last")
        assertEquals("40.00", recent.totalAmount)
        assertEquals("3.00", recent.totalTips)
        assertEquals(5L, recent.pagination.totalItems)

        val highest = read { repository.getPaginatedBills(start, end, sort = StatisticsSortOption.HIGHEST) }
        assertEquals(listOf(1L, 2L, 5L, 3L, 4L), highest.bills.map { it.billId }, "22 > 11 > 7 > 5 > -5, not text order")

        val secondPage = read { repository.getPaginatedBills(start, end, page = 1, pageSize = 2, sort = StatisticsSortOption.OLDEST) }
        assertEquals(listOf(2L, 5L), secondPage.bills.map { it.billId })
        assertEquals(3, secondPage.pagination.totalPages)
    }

    @Test
    fun `the Zahlungsart filter keeps a stornoed sale and its Storno together`() {
        val ec = read { repository.getPaginatedBills(start, end, sort = StatisticsSortOption.OLDEST, paymentTypes = listOf("EC")) }
        assertEquals(listOf(3L, 4L, 2L, 1L), ec.bills.map { it.billId })
        assertEquals("33.00", ec.totalAmount, "22 + 11 + 5 - 5")
    }

    @Test
    fun `table cards, table sessions and employee groups report revenue bills only`() {
        val cards = read { repository.getPaginatedTableCards(start, end) }.tableCards
        assertEquals(listOf("1", "2"), cards.map { it.tableNumber })
        assertEquals(listOf("20.00", "11.00"), cards.map { it.totalRevenue })
        assertEquals(listOf("2.00", "1.00"), cards.map { it.totalTips })
        assertEquals(listOf(3, 2), cards.map { it.totalBillCount })
        assertEquals(listOf(1, 1), cards.map { it.sessionCount })

        val sessions = read { repository.getSessionSummariesForTable(1, start, end) }
        assertEquals(listOf(1L), sessions.map { it.sessionId })
        assertEquals(listOf(1L, 3L, 4L), sessions.single().bills.map { it.billId }, "by the bill's own end")
        assertEquals("20.00", sessions.single().revenue)

        val groups = read { repository.getPaginatedEmployeeGroups(start, end, hrNames = true) }.employeeGroups
        assertEquals(listOf("A1", "B1"), groups.map { it.employeeNumber })
        assertEquals(listOf("Anna Arndt", "bert"), groups.map { it.displayName })
        assertEquals(listOf("anna", "bert"), groups.map { it.employeeName })
        assertEquals(listOf("20.00", "11.00"), groups.map { it.totalRevenue })
        assertEquals(listOf(1, 1), groups.map { it.billCount })
        assertEquals(listOf(1L, 4L, 3L), groups.first().bills.map { it.billId })
    }

    @Test
    fun `payment records page by payment time or by exact amount`() {
        val highest = read { repository.getPaymentRecords(start, end, sort = StatisticsSortOption.HIGHEST) }
        assertEquals(listOf("12.00", "11.00", "10.00", "7.00", "5.00"), highest.payments.map { it.amount })
        val recent = read { repository.getPaymentRecords(start, end, pageSize = 2) }
        assertEquals(listOf(15L, 13L), recent.payments.map { it.id })
        assertEquals(5L, recent.pagination.totalItems)
    }

    @Test
    fun `sessions are paged newest start first and summarised through the port`() {
        val page = read { repository.getPaginatedSessions(start, end) }
        assertEquals(2L, page.pagination.totalItems)
        assertEquals(listOf<Pair<Long, UUID?>>(2L to null, 1L to null), sessionSummaryCalls)
        val completed = read { repository.getPaginatedSessions(start, end, completed = true) }
        assertEquals(1L, completed.pagination.totalItems)
    }

    @Test
    fun `cancelled items carry the operator, the product and the line price`() {
        val cancelled = read { repository.getCanceledItems(start, end) }
        assertEquals("4.50", cancelled.totalAmount)
        val item = cancelled.canceledItems.single()
        assertEquals("Cola", item.itemName)
        assertEquals("4.50", item.unitPrice)
        assertEquals("-", item.billNumber)
        assertEquals("anna", item.displayName, "no HR name without hrNames")
    }

    @Test
    fun `trends series sum to the overview by attributed day and clock hour`() {
        val trends = read { repository.getSalesTrends(start, end, "EUR") }
        // rt77: the series sum the headline totalRevenue (paid less employee tips), not billedRevenue (30.00).
        assertEquals(mapOf("2026-09-10" to "31.00"), trends.dailyRevenue)
        assertEquals(mapOf("2026-09-10" to 2), trends.dailyTransactionCounts)
        assertEquals("20.00", trends.hourlyRevenue[11], "bill 1: 22.00 paid less the 2.00 employee tip")
        assertEquals("11.00", trends.hourlyRevenue[12], "bill 2: 11.00 paid, the 1.00 owner tip is revenue")
        assertEquals(24, trends.hourlyRevenue.size)
        assertEquals(mapOf(11 to "22.00", 12 to "11.00"), read { repository.getHourlySalesDistribution(LocalDate(2026, 9, 10)) })
    }

    @Test
    fun `the Katalog nets item promotions and reconciles with the revenue`() {
        val sellers = read { repository.getBestSellers(start, end, "EUR") }
        assertEquals(listOf("21.50", "8.00"), sellers.topProductsByRevenue.map { it.revenue })
        assertEquals(listOf(2L, 1L), sellers.topProductsByQuantity.map { it.quantitySold })

        val categories = read { repository.getCategoryPerformance(start, end, "EUR") }
        val drinks = categories.categoryMetrics.single()
        assertEquals("29.50", drinks.totalRevenue)
        assertEquals(2, drinks.productCount)
        assertEquals(3L, drinks.totalQuantitySold)
        assertEquals("6.67", drinks.averagePrice)
        assertEquals("0.00", categories.billWidePromotions)
        assertEquals("1.00", categories.ownerTips)
        assertEquals("30.50", categories.reconciledRevenue)
    }

    @Test
    fun `extras merge legacy and snapshotted rows and promotions sum their deductions`() {
        val extras = read { repository.getExtrasBreakdown(start, end, "EUR") }
        assertEquals(listOf("Shot", "Sahne"), extras.map { it.optionName })
        assertEquals(listOf(2L, 2L), extras.map { it.timesChosen })
        assertEquals(listOf("3.0000", "1.6000"), extras.map { it.addedRevenue })

        val promotion = read { repository.getPromotionBreakdown(start, end, "EUR") }.single()
        assertEquals("Happy (Cola)", promotion.name)
        assertEquals(1L, promotion.timesApplied)
        assertEquals("0.5000", promotion.totalDeducted)
    }

    @Test
    fun `the financial overview splits gross, VAT, payment mix and refunds over one bill set`() {
        val financial = read { repository.getFinancialOverview(start, end, "EUR") }
        assertEquals("31.00", financial.grossRevenue)
        assertEquals("26.21", financial.netRevenue)
        assertEquals("5.00", financial.totalRefunds)
        assertEquals("3.00", financial.totalTips)
        assertEquals("7.00", financial.receivableCleared)
        val vat = financial.vatBreakdown.getValue("Normal")
        assertEquals(listOf("19", "4.79", "25.21", "30.00"), listOf(vat.vatRate, vat.vatAmount, vat.netAmount, vat.totalAmount))
        assertEquals(2, vat.transactionCount)
        assertEquals("19.00", financial.paymentMethodBreakdown.getValue("BAR").totalAmount)
        assertEquals("47.50", financial.paymentMethodBreakdown.getValue("BAR").revenuePercentage)
        assertEquals("52.50", financial.paymentMethodBreakdown.getValue("EC").revenuePercentage)
        assertEquals("19.00", financial.cashFlow.cashSales)
        val day = financial.dailyFinancialSummary.getValue("2026-09-10")
        assertEquals(listOf("31.00", "26.21", "4.79"), listOf(day.grossRevenue, day.netRevenue, day.vatAmount))
        assertEquals(2, day.transactionCount)
    }

    @Test
    fun `product performance and the data range`() {
        val cola = read { repository.getProductPerformance(1, LocalDate(2026, 9, 1), LocalDate(2026, 9, 30)) }
        assertEquals("22.00", cola.revenue)
        assertEquals(2L, cola.quantitySold)
        assertEquals(LocalDate(2026, 9, 1) to LocalDate(2026, 9, 10), read { repository.getDataDateRange() })
    }

    /**
     * One day of trading, 2026-09-10, plus a bill the August Z-Bon booked (outside the window) and a training bill:
     *
     * | bill | operator | table | amounts (bill / paid / tip) | kind |
     * |---|---|---|---|---|
     * | 1 | Anna | 1 | 20 / 22 / 2 EMPLOYEE, discount 1, promotion 0.5 | sale, in Z-Bon 2 (closes 23:00) |
     * | 2 | Bert | 2 | 10 / 11 / 1 OWNER | sale, no Z-Bon yet |
     * | 3 | Anna | 1 | 5 / 5 | cancelled original |
     * | 4 | Anna | 1 | -5 / -5 | its Storno |
     * | 5 | Bert | 2 | 7 / 7 | receivable clearing |
     * | 6 | Anna | 1 | 1 / 1 | booked by the August Z-Bon 1 |
     * | 7 | Anna | 1 (training session) | 99 / 99 | training |
     */
    private fun seed() {
        exec("INSERT INTO employees (employee_id, username, employee_number) VALUES ('$ANNA', 'anna', 'A1'), ('$BERT', 'bert', 'B1')")
        exec(
            "INSERT INTO location_types (id, \"name\", english_name, chinese_name, sort_order, created_at, updated_at) " +
                "VALUES (1, 'Innen', 'Indoor', 'Innen', 0, '$T0', '$T0')",
        )
        exec("INSERT INTO r_table (table_id, table_number, location_type_id, created_at) VALUES (1, '1', 1, '$T0'), (2, '2', 1, '$T0')")
        exec(
            "INSERT INTO table_session (table_session_id, table_id, employee_id, start_time, end_time, completed, is_training) VALUES " +
                "(1, 1, '$ANNA', '${at(11, 0)}', '${at(12, 20)}', TRUE, FALSE), " +
                "(2, 2, '$BERT', '${at(12, 0)}', NULL, FALSE, FALSE), " +
                "(3, 1, '$ANNA', '${at(13, 0)}', NULL, FALSE, TRUE)",
        )
        exec("INSERT INTO zbon (zbon_id, end_time) VALUES (1, '2026-08-31T23:00:00.000000'), (2, '${at(23, 0)}')")
        bill(
            1,
            ANNA,
            1,
            "20.0000",
            "22.0000",
            "2.0000",
            start = at(11, 30),
            end = at(12, 0),
            extra = "zbon_id = 2, discount_amount = '1.0000', promotion_amount = '0.5000'",
        )
        bill(2, BERT, 2, "10.0000", "11.0000", "1.0000", start = at(12, 0), end = at(12, 30), extra = "tip_recipient = 'OWNER'")
        bill(3, ANNA, 1, "5.0000", "5.0000", "0.0000", start = at(12, 5), end = at(12, 10), extra = "deleting_reason = 'falsch'")
        bill(4, ANNA, 1, "-5.0000", "-5.0000", "0.0000", start = at(12, 15), end = at(12, 15), extra = "deleted_bill_id = 3")
        bill(5, BERT, 2, "7.0000", "7.0000", "0.0000", start = at(12, 35), end = at(12, 40), extra = "clears_sales_invoice_id = 99")
        bill(6, ANNA, 1, "1.0000", "1.0000", "0.0000", start = "2026-09-01T00:10:00.000000", end = "2026-09-01T00:30:00.000000", extra = "zbon_id = 1")
        bill(7, ANNA, 3, "99.0000", "99.0000", "0.0000", start = at(13, 30), end = at(13, 40), extra = "is_training = TRUE")

        exec(
            "INSERT INTO payment_type (id, \"name\", is_cash, is_active, updated_at) VALUES (1, 'BAR', TRUE, TRUE, '$T0'), (2, 'EC', FALSE, TRUE, '$T0')",
        )
        exec(
            "INSERT INTO payment (id, bill_id, payment_type_id, amount, payment_status, payment_time, currency) VALUES " +
                "(11, 1, 1, '12.0000', 'COMPLETED', '${at(12, 0)}', 'EUR'), " +
                "(12, 1, 2, '10.0000', 'COMPLETED', '${at(12, 1)}', 'EUR'), " +
                "(13, 2, 2, '11.0000', 'COMPLETED', '${at(12, 30)}', 'EUR'), " +
                "(14, 3, 2, '5.0000', 'REFUNDED', '${at(12, 10)}', 'EUR'), " +
                "(15, 5, 1, '7.0000', 'COMPLETED', '${at(12, 40)}', 'EUR'), " +
                "(16, 7, 1, '99.0000', 'COMPLETED', '${at(13, 40)}', 'EUR')",
        )
        exec("INSERT INTO vat (id, vat_class, vat_rate) VALUES ('A', 'Normal', '0.1900')")
        exec(
            "INSERT INTO bill_vat_detail (id, bill_id, vat_id, vat_amount, net_amount, total_amount) VALUES " +
                "(1, 1, 'A', '3.1933', '16.8067', '20.0000'), (2, 2, 'A', '1.5966', '8.4034', '10.0000'), " +
                "(3, 3, 'A', '0.7983', '4.2017', '5.0000')",
        )
        exec("INSERT INTO product_category (id, \"name\", sort_position, updated_at) VALUES (1, 'Getränke', '1.00000', '$T0')")
        exec(
            "INSERT INTO product (id, product_number, \"name\", price, category_id, product_type, updated_at) VALUES " +
                "(1, 'P1', 'Cola', '6.0000', 1, 'FOOD', '$T0'), (2, 'P2', 'Wasser', '8.0000', 1, 'FOOD', '$T0')",
        )
        exec(
            "INSERT INTO t_order_item (id, table_session_id, bill_id, product_id, unit_price, final_price, item_status, vat_id, take_away) VALUES " +
                "(1, 1, 1, 1, '12.0000', '12.0000', 'PAID', 'A', FALSE), " +
                "(2, 1, 1, 2, '8.0000', '8.0000', 'PAID', 'A', FALSE), " +
                "(3, 1, NULL, 1, '4.5000', '4.5000', 'CANCELLED', 'A', FALSE), " +
                "(4, 2, NULL, 1, '3.0000', '3.0000', 'OPEN', 'A', FALSE), " +
                "(5, 2, 2, 1, '10.0000', '10.0000', 'PAID', 'A', FALSE), " +
                "(6, 1, 3, 1, '5.0000', '5.0000', 'PAID', 'A', FALSE)",
        )
        exec(
            "INSERT INTO cancellation (id, order_item_id, user_mapping_id, created_at, is_training) VALUES (1, 3, '$ANNA', '${at(12, 20)}', FALSE)",
        )
        exec(
            "INSERT INTO promotion (id, \"name\", discount_type, discount_value, scope, target_product_id, valid_from, " +
                "created_by, created_at) " +
                "VALUES (1, 'Happy', 'FIXED_AMOUNT', '0.5000', 'ITEM_SPECIFIC', 1, '$T0', '$ANNA', '$T0')",
        )
        exec(
            "INSERT INTO bill_promotion (id, bill_id, promotion_id, order_item_id, deducted_amount, applied_by, applied_at) " +
                "VALUES (1, 1, 1, 1, '0.5000', '$ANNA', '${at(11, 50)}')",
        )
        exec("INSERT INTO product_extras (id, \"name\", price, updated_at) VALUES (1, 'Sahne', '0.8000', '$T0')")
        exec(
            "INSERT INTO item_extras (id, order_item_id, product_extras_id, option_name_snapshot, price_delta_snapshot, " +
                "group_name_snapshot, quantity) VALUES " +
                "(1, 1, NULL, 'Shot', '1.5000', 'Extras', 2), (2, 5, 1, '', '0.8000', NULL, 1), (3, 2, NULL, 'Sahne', '0.8000', NULL, 1)",
        )
    }

    private fun bill(
        id: Long,
        employee: UUID,
        session: Long,
        amount: String,
        paid: String,
        tips: String,
        start: String,
        end: String,
        extra: String,
    ) {
        exec(
            "INSERT INTO bill (id, employee_id, table_session, bill_number, bill_amount, paid_amount, tips, start_time, end_time) " +
                "VALUES ($id, '$employee', $session, 'RE-$id', '$amount', '$paid', '$tips', '$start', '$end')",
        )
        exec("UPDATE bill SET $extra WHERE id = $id")
    }

    private fun exec(sql: String) {
        engine.driver.execute(null, sql, 0)
    }

    private fun at(
        hour: Int,
        minute: Int,
    ): String = "2026-09-10T${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}:00.000000"

    /** The bill summaries as ids only, recording the session summaries asked for. */
    private inner class RecordingSummaries : BillSummaries {
        override fun summariesOfIds(billIds: List<Long>): List<BillDto.BillSummaryDto> =
            billIds.map {
                BillDto.BillSummaryDto(
                    billId = it,
                    billNumber = "RE-$it",
                    billAmount = "",
                    paidAmount = "",
                    tips = "",
                    endTime = "",
                    employeeNumber = "",
                )
            }

        override fun sessionSummaryOf(
            sessionId: Long,
            employeeId: UUID?,
            hrNames: Boolean,
        ): TableSessionDto.SessionSummaryDto {
            sessionSummaryCalls += sessionId to employeeId
            return TableSessionDto.SessionSummaryDto(
                id = sessionId,
                tableNumber = "",
                employeeInfo = EmployeeDto.EmployeeInfoDto(employeeNumber = "", lastName = null),
                startTime = null,
            )
        }
    }

    private companion object {
        val ANNA: UUID = UUID.fromString("00000000-0000-0000-0000-00000000000a")
        val BERT: UUID = UUID.fromString("00000000-0000-0000-0000-00000000000b")
        const val T0 = "2026-01-01T00:00:00.000000"

        /** An [EmployeeInfoRepository] that answers only the HR-name lookup, from [names]. */
        fun hrNames(names: Map<UUID, String>): EmployeeInfoRepository =
            Proxy.newProxyInstance(EmployeeInfoRepository::class.java.classLoader, arrayOf(EmployeeInfoRepository::class.java)) { _, method, args ->
                require(method.name == "displayNamesByEmployeeIds") { "unexpected call ${method.name}" }
                @Suppress("UNCHECKED_CAST")
                names.filterKeys { it in (args[0] as Collection<UUID>) }
            } as EmployeeInfoRepository
    }
}
