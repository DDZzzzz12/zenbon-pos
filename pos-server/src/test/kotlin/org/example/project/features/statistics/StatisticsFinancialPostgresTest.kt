package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.billRow
import org.example.project.testutils.seed.platform.row
import org.example.project.testutils.seed.platform.statisticsRepository
import org.example.project.testutils.seed.platform.tableWithSessionRef
import org.example.project.testutils.seed.platform.zBonRef
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.koin.core.context.stopKoin
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * Runs `getFinancialOverview` against a real PostgreSQL (zonky embedded PG).
 *
 * The Z-Bon attribution groups by `COALESCE(zbon.end_time, now)`. Postgres enforces that a grouped
 * SELECT expression match the GROUP BY expression exactly, so if the `now` fallback is a bound
 * parameter (a fresh `$N` per occurrence) the two COALESCEs read as different expressions and
 * Postgres throws "end_time must appear in the GROUP BY clause". H2 tolerated it. This test pins
 * the financial aggregation on the real dialect.
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("StatisticsRepositoryImpl.getFinancialOverview runs on real PostgreSQL")
class StatisticsFinancialPostgresTest {
    private lateinit var db: TestDbScope
    private val repo by lazy { db.statisticsRepository() }

    private val day = LocalDate(2026, 6, 10)
    private val windowStart = LocalDate(2026, 6, 1).atTime(0, 0, 0)
    private val windowEnd = LocalDate(2026, 6, 30).atTime(23, 59, 59)

    @BeforeAll
    fun startDatabase() {
        stopKoin()
        db = TestDbScope.open()

        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val vat = db.seed.defaultVatRates()[0]
        val cash = db.seed.paymentType(name = "Cash")
        val tws = db.seed.tableWithSessionRef("PGFIN")
        val zbon =
            db.seed.zBonRef(
                shop = shop,
                employee = admin,
                start = day.atTime(0, 0, 0),
                end = day.atTime(23, 59, 59),
                nummer = 1L,
            )
        run {
            val bill =
                db.seed.billRow(
                    "employee_id" to tws.session.employeeId,
                    "table_session" to tws.session.id,
                    "bill_number" to "PGFIN-1",
                    "bill_amount" to BigDecimal("42.0000"),
                    "paid_amount" to BigDecimal("42.0000"),
                    "start_time" to day.atTime(12, 0, 0),
                    "end_time" to day.atTime(12, 0, 0),
                    "is_training" to false,
                    "zbon_id" to zbon.id,
                )
            db.seed.row(
                "payment",
                "bill_id" to bill.id,
                "payment_type_id" to cash.id,
                "amount" to BigDecimal("42.0000"),
                "payment_status" to PaymentStatus.COMPLETED,
                "payment_time" to day.atTime(12, 0, 0),
                "currency" to "EUR",
            )
            db.seed.row(
                "bill_vat_detail",
                "bill_id" to bill.id,
                "vat_id" to vat,
                "net_amount" to BigDecimal("35.2941"),
                "vat_amount" to BigDecimal("6.7059"),
                "total_amount" to BigDecimal("42.0000"),
            )
        }
    }

    @AfterAll
    fun stopDatabase() {
        db.close()
    }

    @Test
    fun `the grouped query executes and attributes by the Z-Bon day`() {
        val fin =
            db.seed.read {
                repo.getFinancialOverview(windowStart, windowEnd, "EUR", null, false)
            }
        assertEquals("42.00", fin.grossRevenue, "the payment total for the Z-Bon day")
        assertEquals(
            "Cash",
            fin.paymentMethodBreakdown.values
                .single()
                .paymentMethod,
        )
    }
}
