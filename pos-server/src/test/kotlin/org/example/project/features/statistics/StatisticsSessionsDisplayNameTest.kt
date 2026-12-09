package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.platform.billSummaries
import org.example.project.testutils.seed.platform.linkedEmployeeInfo
import org.example.project.testutils.seed.platform.statisticsRepository
import org.example.project.testutils.seed.platform.terminalDeviceEmployee
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.historicCancellation
import org.example.project.testutils.seed.sales.historicPayment
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals

/**
 * UI review follow-ups 5, 6 and 7, sessions leg: `getPaginatedSessions` and `MapperBillSummaries.sessionSummaryOf` name an
 * operator by the HR last name only when the caller may read personnel data (`hrNames`, i.e. `EMPLOYEE_READ`), and by
 * the username otherwise (fail closed, also for an operator with no personnel record). The by-employee and
 * canceled-items legs are in [StatisticsEmployeeDisplayNameTest]; the route-level gate is
 * `StatisticsSessionsOperatorNameGateTest`.
 *
 * On TestDb since step 5 S4s (`sessionSummaryOf` reads records). The old mapper test, which called the `TableSession` /
 * `Employee` entity mappers directly, is replaced by the `sessionSummaryOf` cases below; the `forActiveSession` variant
 * of that entity mapper had no caller in main code and went with it.
 */
@Tag("testdb")
@DisplayName("Statistics session operator display names and the session summary")
class StatisticsSessionsDisplayNameTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }
    private val summaries by lazy { db.billSummaries() }
    private val at = LocalDate(2026, 10, 16).atTime(12, 0, 0)
    private val sessionIds = mutableMapOf<String, Long>()

    @Test
    fun `sessions carry the personnel last name only with hrNames`() =
        testDbApp(setupData = { scope -> seedThreeOperators(scope) }) { _, _ ->
            fun lastNameOf(hrNames: Boolean) =
                db.seed.read {
                    repo
                        .getPaginatedSessions(LocalDate(2000, 1, 1).atTime(0, 0), LocalDate(2100, 1, 1).atTime(0, 0), hrNames = hrNames)
                        .sessions
                        .single { it.employeeInfo.employeeNumber == "TBL_DN1" }
                        .employeeInfo
                        .lastName
                }

            assertEquals("Kern", lastNameOf(hrNames = true))
            assertEquals("tbl_DN1", lastNameOf(hrNames = false))
        }

    /**
     * Follow-up 7: the guard sits in the summary itself, so a session summary built by any (future) path names the
     * operator by the username unless the caller says it may read personnel data, and an operator with no personnel
     * record is named by the username even then.
     */
    @Test
    fun `the session summary names by the username unless asked for the HR name`() =
        testDbApp(setupData = { scope -> seedThreeOperators(scope) }) { _, _ ->
            val withRecord = db.seed.read { summaries.sessionSummaryOf(sessionOf("DN1"), null, hrNames = false) }
            assertEquals("tbl_DN1", withRecord.employeeInfo.lastName, "default fails closed")
            assertEquals(
                "Kern",
                db.seed
                    .read { summaries.sessionSummaryOf(sessionOf("DN1"), null, hrNames = true) }
                    .employeeInfo.lastName,
            )

            val withoutRecord = db.seed.read { summaries.sessionSummaryOf(sessionOf("DN2"), null, hrNames = true) }
            assertEquals("tbl_DN2", withoutRecord.employeeInfo.lastName, "no personnel record: the username, even with hrNames")
            assertEquals("TBL_DN2", withoutRecord.employeeInfo.employeeNumber)
        }

    @Test
    fun `the session summary carries the table, the counts and every bill of the session, oldest first`() =
        testDbApp(setupData = { scope -> seedThreeOperators(scope) }) { _, _ ->
            val dn1 = db.seed.read { summaries.sessionSummaryOf(sessionOf("DN1"), null, hrNames = false) }
            assertEquals("DN1", dn1.tableNumber)
            assertEquals(1L, dn1.itemCount, "the cancelled line counts")
            assertEquals(0L, dn1.orderCount)
            assertEquals(listOf("DN1-1"), dn1.bills.orEmpty().map { it.billNumber })

            val dn2 = db.seed.read { summaries.sessionSummaryOf(sessionOf("DN2"), null, hrNames = false) }
            assertEquals(listOf("DN2-1", "DN3-1"), dn2.bills.orEmpty().map { it.billNumber })
            assertEquals(
                dn2.bills
                    .orEmpty()
                    .map { it.billId }
                    .sorted(),
                dn2.bills.orEmpty().map { it.billId },
            )
        }

    @Test
    fun `the session summary lists only the bills of the filtered employee`() =
        testDbApp(setupData = { scope -> seedThreeOperators(scope) }) { _, _ ->
            val owner = db.seed.employeeByUsername("tbl_DN2").id
            val device = db.seed.terminalDeviceEmployee().id
            val sessionId = sessionOf("DN2")

            val ownBills =
                db.seed
                    .read { summaries.sessionSummaryOf(sessionId, owner, hrNames = false) }
                    .bills
                    .orEmpty()
            assertEquals(listOf("DN2-1"), ownBills.map { it.billNumber })

            val deviceBills =
                db.seed
                    .read { summaries.sessionSummaryOf(sessionId, device, hrNames = false) }
                    .bills
                    .orEmpty()
            assertEquals(listOf("DN3-1"), deviceBills.map { it.billNumber })

            val other = db.seed.employeeByUsername("tbl_DN1").id
            val none = db.seed.read { summaries.sessionSummaryOf(sessionId, other, hrNames = false) }
            assertEquals(emptyList(), none.bills.orEmpty().map { it.billNumber }, "an employee with no bill on the session gets an empty list")
            assertEquals("tbl_DN2", none.employeeInfo.lastName, "the operator is still the session's, not the filter's")
        }

    private fun sessionOf(table: String): Long = sessionIds.getValue(table)

    /** DN1 with a personnel record (and a paid bill + a cancellation), DN2 without, the device account. */
    private fun seedThreeOperators(scope: TestDbScope) {
        db = scope
        val seed = scope.seed
        seed.shop()
        val category = seed.category(name = "DNCat")
        val product = seed.createProduct(categoryId = category.id, productName = "Schnitzel", productNumber = "DN-P1")
        val vat = seed.defaultVatRates().first()
        val paymentType = seed.paymentType("Cash")
        val withRecord = seed.tableWithSession("DN1")
        val withoutRecord = seed.tableWithSession("DN2")
        sessionIds["DN1"] = withRecord.sessionId
        sessionIds["DN2"] = withoutRecord.sessionId
        val withRecordOwner = seed.employeeByUsername("tbl_DN1").id
        val withoutRecordOwner = seed.employeeByUsername("tbl_DN2").id
        val device = seed.terminalDeviceEmployee().id

        seed.linkedEmployeeInfo(withRecordOwner, first = "Klara", last = "Kern", stamp = STAMP)
        val paid = bill(seed, "DN1-1", withRecordOwner, withRecord.sessionId)
        seed.historicPayment(paid, paymentType.id, "10.00", at)
        bill(seed, "DN2-1", withoutRecordOwner, withoutRecord.sessionId)
        bill(seed, "DN3-1", device, withoutRecord.sessionId)
        val item = seed.orderLine(withRecord.sessionId, product.id, vat, unitPrice = "4.5000", status = ItemStatus.CANCELLED)
        seed.historicCancellation(item, "dropped", withRecordOwner, at, signingStatus = TseSigningStatus.PENDING)
    }

    private fun bill(
        seed: TestSeed,
        number: String,
        employee: UUID,
        sessionId: Long,
    ) = seed.historicBill(
        BillRow(
            employeeId = employee,
            sessionId = sessionId,
            billNumber = number,
            billAmount = "10.00",
            paidAmount = "10.00",
            startTime = at,
            endTime = at,
            tips = "1.00",
        ),
    )

    private companion object {
        val STAMP: LocalDateTime = LocalDateTime.parse("2026-10-01T10:00")
    }
}
