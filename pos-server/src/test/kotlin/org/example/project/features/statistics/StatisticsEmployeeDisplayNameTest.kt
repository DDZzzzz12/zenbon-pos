package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import org.example.project.core.domain.dto.statistics.StatisticsDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.createProduct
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
 * UI review follow-ups 5 and 6: the statistics operator rollups name an operator by the HR name
 * (`employee_info` first + last name) only when the caller may read personnel data (`hrNames`, i.e.
 * `EMPLOYEE_READ`), and by the username label otherwise. `employeeName` stays the username on the
 * wire for older clients; `displayName` is always filled. The route-level gate is
 * `StatisticsOperatorNameGateTest`.
 *
 * On TestDb since step 5 S4r: the by-employee and canceled-items legs. The sessions leg and the mapper test are in
 * [StatisticsSessionsDisplayNameTest].
 */
@Tag("testdb")
@DisplayName("Statistics operator display names")
class StatisticsEmployeeDisplayNameTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }
    private val start = LocalDate(2026, 10, 1).atTime(0, 0, 0)
    private val end = LocalDate(2026, 10, 31).atTime(23, 59, 59)
    private val at = LocalDate(2026, 10, 16).atTime(12, 0, 0)

    private fun groups(hrNames: Boolean) =
        db.seed.read {
            repo
                .getPaginatedEmployeeGroups(start, end, null, 0, 50, StatisticsDto.StatisticsSortOption.RECENT, false, null, hrNames)
                .employeeGroups
                .associateBy { it.employeeNumber }
        }

    @Test
    fun `with hrNames an employee with a personnel record is named by it, one without by the username`() =
        testDbApp(setupData = { scope -> seedThreeOperators(scope) }) { _, _ ->
            val groups = groups(hrNames = true)

            val named = groups.getValue("TBL_DN1")
            assertEquals("Klara Kern", named.displayName)
            assertEquals("tbl_DN1", named.employeeName, "the username field stays on the wire")

            val unnamed = groups.getValue("TBL_DN2")
            assertEquals("tbl_DN2", unnamed.displayName)
            assertEquals("tbl_DN2", unnamed.employeeName)

            val terminal = groups.getValue(TerminalEmployee.EMPLOYEE_NUMBER)
            assertEquals(TerminalEmployee.DISPLAY_NAME, terminal.displayName)
        }

    @Test
    fun `without hrNames every operator is named by the username, personnel record or not`() =
        testDbApp(setupData = { scope -> seedThreeOperators(scope) }) { _, _ ->
            val groups = groups(hrNames = false)

            assertEquals("tbl_DN1", groups.getValue("TBL_DN1").displayName)
            assertEquals("tbl_DN2", groups.getValue("TBL_DN2").displayName)
            assertEquals(TerminalEmployee.DISPLAY_NAME, groups.getValue(TerminalEmployee.EMPLOYEE_NUMBER).displayName)
        }

    @Test
    fun `the repository defaults to usernames, so a call site that forgets the gate leaks nothing`() =
        testDbApp(setupData = { scope -> seedThreeOperators(scope) }) { _, _ ->
            val named = db.seed.read { repo.getPaginatedEmployeeGroups(start, end).employeeGroups.single { it.employeeNumber == "TBL_DN1" } }
            assertEquals("tbl_DN1", named.displayName)
            val cancelled = db.seed.read { repo.getCanceledItems(start, end).canceledItems.single() }
            assertEquals("tbl_DN1", cancelled.displayName)
        }

    @Test
    fun `cancelled items carry the HR name only with hrNames`() =
        testDbApp(setupData = { scope -> seedThreeOperators(scope) }) { _, _ ->
            val withNames = db.seed.read { repo.getCanceledItems(start, end, null, false, hrNames = true).canceledItems.single() }
            assertEquals("Klara Kern", withNames.displayName)
            assertEquals("tbl_DN1", withNames.employeeName, "the username field stays on the wire")

            val without = db.seed.read { repo.getCanceledItems(start, end, null, false, hrNames = false).canceledItems.single() }
            assertEquals("tbl_DN1", without.displayName)
            assertEquals("tbl_DN1", without.employeeName)
        }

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
