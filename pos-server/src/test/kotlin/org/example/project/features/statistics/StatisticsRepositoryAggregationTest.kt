package org.example.project.features.statistics

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.atTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.features.statistics.data.repository.StatisticsRepositoryImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.billRow
import org.example.project.testutils.seed.platform.row
import org.example.project.testutils.seed.platform.statisticsRepository
import org.example.project.testutils.seed.platform.tableWithSessionRef
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * Repository-level tests for the consolidated statistics aggregation queries.
 *
 * Verifies that the single-scan bill classification in [StatisticsRepositoryImpl.getSalesOverviewSummary]
 * (active vs. storno vs. cancelled vs. training + active-only discount total) and the
 * single-join fetch in [StatisticsRepositoryImpl.getCanceledItems] produce the same
 * results as the previous multi-query implementations.
 */
@Tag("testdb")
@DisplayName("Statistics repository aggregation queries")
class StatisticsRepositoryAggregationTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }

    private val today = currentTimeStamp().date
    private val rangeStart = today.minus(1, DateTimeUnit.DAY).atTime(0, 0, 0)
    private val rangeEnd = today.plus(1, DateTimeUnit.DAY).atTime(23, 59, 59)

    @Test
    fun `getSalesOverviewSummary classifies active, storno, cancelled and training bills and sums active-only discounts`() {
        testDbApp(
            setupData = { scope ->
                db = scope

                db.seed.admin()
                val normal = db.seed.tableWithSessionRef("AGG1")
                val trainingTws = db.seed.tableWithSessionRef("AGG2")
                val billTime = today.atTime(12, 0, 0)

                run {
                    val session = normal.session
                    val employee = session.employeeId

                    // Active bill: paid = billAmount + tips; discount counts toward totalDiscounts.
                    // The recipient is stated rather than left to the column default, because it is
                    // now load-bearing: an EMPLOYEE tip (TrinkgeldAN) is not turnover. EMPLOYEE is
                    // also what production would derive here — this session's closer is the CASHIER
                    // TestData.createTableWithSession makes, and BillRepositoryImpl gives every
                    // non-ADMIN closer TrinkgeldAN.
                    db.seed.billRow(
                        "employee_id" to employee,
                        "table_session" to session.id,
                        "bill_number" to "AGG-ACTIVE",
                        "bill_amount" to BigDecimal("20.0000"),
                        "paid_amount" to BigDecimal("22.0000"),
                        "tips" to BigDecimal("2.0000"),
                        "tip_recipient" to TipRecipient.EMPLOYEE,
                        "discount_amount" to BigDecimal("5.0000"),
                        "start_time" to billTime,
                        "end_time" to billTime,
                        "is_training" to false,
                    )

                    // Cancelled original (deletingReason set): excluded from revenue + discounts
                    val cancelled =
                        db.seed.billRow(
                            "employee_id" to employee,
                            "table_session" to session.id,
                            "bill_number" to "AGG-CANCELLED",
                            "bill_amount" to BigDecimal("10.0000"),
                            "paid_amount" to BigDecimal("10.0000"),
                            "discount_amount" to BigDecimal("3.0000"),
                            "start_time" to billTime,
                            "end_time" to billTime,
                            "is_training" to false,
                        )

                    // Storno / reverse bill (deletedBillId set): negative amounts, feeds refundRevenue
                    db.seed.billRow(
                        "employee_id" to employee,
                        "table_session" to session.id,
                        "bill_number" to "AGG-STORNO",
                        "bill_amount" to BigDecimal("-10.0000"),
                        "paid_amount" to BigDecimal("-10.0000"),
                        "discount_amount" to BigDecimal("3.0000"),
                        "start_time" to billTime,
                        "end_time" to billTime,
                        "deleted_bill_id" to cancelled.id,
                        "is_training" to false,
                    )
                    cancelled.deletingReason = "wrong order"

                    // Training bill on a training session: excluded everywhere
                    val trainingSession = trainingTws.session
                    trainingSession.isTraining = true
                    db.seed.billRow(
                        "employee_id" to trainingSession.employeeId,
                        "table_session" to trainingSession.id,
                        "bill_number" to "AGG-TRAINING",
                        "bill_amount" to BigDecimal("99.0000"),
                        "paid_amount" to BigDecimal("99.0000"),
                        "discount_amount" to BigDecimal("7.0000"),
                        "start_time" to billTime,
                        "end_time" to billTime,
                        "is_training" to true,
                    )
                }

                db.seed.read {
                    val overview = repo.getSalesOverviewSummary(rangeStart, rangeEnd, "EUR", null, false)

                    // Active bill only. This expectation was 22.00 — the bill's whole paidAmount —
                    // until plan 2026-09-16 P1.4 (E2E-2026-09-15 N1). 2.00 of that 22.00 is an
                    // EMPLOYEE tip (TrinkgeldAN): non-taxable, and not turnover, so it is no longer
                    // counted as revenue. The tip did not disappear — totalTips below still reports
                    // the full 2.00. The Z-Bon and the DSFinV-K export have always derived revenue
                    // this way; statistics was the outlier.
                    assertEquals(
                        "20.00",
                        overview.totalRevenue,
                        "totalRevenue = paidAmount of active bills, less the employee tips inside it",
                    )
                    assertEquals("20.00", overview.billedRevenue, "billedRevenue = billAmount of active bills")
                    assertEquals("2.00", overview.totalTips, "totalTips from active bills")
                    assertEquals(1, overview.totalBillCount, "storno/cancelled/training bills excluded from count")

                    // Discounts only from active bills (5.00), not cancelled (3), storno (3) or training (7)
                    assertEquals("5.00", overview.totalDiscounts)

                    // Refund = negated paidAmount of storno bills
                    assertEquals("10.00", overview.refundRevenue)

                    // Only the non-training session
                    assertEquals(1, overview.totalSessionCount)

                    assertEquals("0.00", overview.canceledRevenue)
                    assertEquals("0.00", overview.openItemAmount)
                }
            },
        ) { _, _ -> }
    }

    @Test
    fun `getCanceledItems returns joined item, bill, product and employee data in one query`() {
        testDbApp(
            setupData = { scope ->
                db = scope

                db.seed.admin()
                val category = db.seed.category(name = "AggCat")
                val product =
                    db.seed.product(
                        categoryId = category.id,
                        name = "Schnitzel",
                        productNumber = "AGG-P1",
                    )
                val vat = db.seed.defaultVatRates().first()
                val tws = db.seed.tableWithSessionRef("AGG3")
                val earlier = today.atTime(10, 0, 0)
                val later = today.atTime(11, 0, 0)

                run {
                    val session = tws.session
                    val employee = session.employeeId

                    val bill =
                        db.seed.billRow(
                            "employee_id" to employee,
                            "table_session" to session.id,
                            "bill_number" to "AGG-BILL-1",
                            "bill_amount" to BigDecimal("4.5000"),
                            "paid_amount" to BigDecimal("4.5000"),
                            "start_time" to earlier,
                            "end_time" to earlier,
                            "is_training" to false,
                        )

                    val itemWithBill =
                        db.seed.row(
                            "t_order_item",
                            "table_session_id" to session.id,
                            "bill_id" to bill.id,
                            "product_id" to product.id,
                            "unit_price" to BigDecimal("4.5000"),
                            "final_price" to BigDecimal("4.5000"),
                            "item_status" to ItemStatus.CANCELLED,
                            "vat_id" to vat,
                            "take_away" to false,
                        )
                    val itemWithoutBill =
                        db.seed.row(
                            "t_order_item",
                            "table_session_id" to session.id,
                            "product_id" to product.id,
                            "unit_price" to BigDecimal("3.2500"),
                            "final_price" to BigDecimal("3.2500"),
                            "item_status" to ItemStatus.CANCELLED,
                            "vat_id" to vat,
                            "take_away" to false,
                        )
                    val trainingItem =
                        db.seed.row(
                            "t_order_item",
                            "table_session_id" to session.id,
                            "product_id" to product.id,
                            "unit_price" to BigDecimal("50.0000"),
                            "final_price" to BigDecimal("50.0000"),
                            "item_status" to ItemStatus.CANCELLED,
                            "vat_id" to vat,
                            "take_away" to false,
                        )

                    db.seed.row(
                        "cancellation",
                        "order_item_id" to itemWithBill.id,
                        "user_mapping_id" to employee,
                        "created_at" to earlier,
                        "reason" to "dropped",
                    )
                    db.seed.row(
                        "cancellation",
                        "order_item_id" to itemWithoutBill.id,
                        "user_mapping_id" to employee,
                        "created_at" to later,
                    )
                    // Training cancellation must be filtered out
                    db.seed.row(
                        "cancellation",
                        "order_item_id" to trainingItem.id,
                        "user_mapping_id" to employee,
                        "created_at" to later,
                        "is_training" to true,
                    )
                }

                db.seed.read {
                    val result = repo.getCanceledItems(rangeStart, rangeEnd, null, false)

                    assertEquals(2, result.totalCount, "training cancellation excluded")
                    assertEquals("7.75", result.totalAmount)

                    // Ordered by createdAt DESC: item without bill (later) first
                    val first = result.canceledItems[0]
                    assertEquals("Schnitzel", first.itemName)
                    assertEquals("3.25", first.unitPrice)
                    assertEquals("3.25", first.totalAmount)
                    assertEquals("-", first.billNumber, "no bill -> placeholder")
                    assertEquals("", first.reason, "null reason -> empty string")
                    assertEquals(1, first.quantity)

                    val second = result.canceledItems[1]
                    assertEquals("Schnitzel", second.itemName)
                    assertEquals("4.50", second.unitPrice)
                    assertEquals("4.50", second.totalAmount)
                    assertEquals("AGG-BILL-1", second.billNumber)
                    assertEquals("dropped", second.reason)
                }
            },
        ) { _, _ -> }
    }
}
