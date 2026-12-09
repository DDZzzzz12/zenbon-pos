package org.example.project.features.bill

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.error.PosErrorCode
import org.example.project.db.DatabaseEngine
import org.example.project.features.bill.data.repository.BillNumberSequenceRepositoryImpl
import org.example.project.features.bill.data.service.BillNumberAllocator
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.data.service.BillServiceImpl
import org.example.project.features.bill.domain.repository.BillNumberSequenceRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Real-TSE QA rt14 (b): two of five parallel bills lost the `bill_number_sequence` row lock, were
 * retried and saved — yet each attempt left an ERROR stack trace and a FAILED `CREATE_BILL` audit
 * row (entity "FAILED") for a bill that exists. The audit sat INSIDE the retry loop. Only the final
 * outcome may be audited: one SUCCESS row when a retry resolves the conflict, one FAILED row when
 * it does not.
 *
 * The conflict is injected where it happened — drawing the bill number, the month counter's increment — as H2's
 * "concurrent update" (the engine's serialization failure). It fails the first [CONFLICTS] draws: that outlasts
 * Exposed's own in-transaction retries, so at least one conflict reaches the service's retry loop
 * whatever Exposed is configured to do (memory: a one-shot SQLException double proves nothing).
 */
@Tag("testdb")
@DisplayName("createBill — a retried bill-number conflict is not audited or logged as a failure")
class BillRetriedConflictAuditTest {
    private val deviceId = "retry-audit-device"

    @AfterEach
    fun reset() {
        BillNumberTracker.clearAll()
    }

    /** Throws a serialization conflict on the first [failures] number draws (the counter increment), then delegates. */
    private class ConflictingNumbers(
        private val delegate: BillNumberSequenceRepository,
        private val failures: Int,
    ) : BillNumberSequenceRepository by delegate {
        var draws = 0

        override fun increment(period: String): Boolean {
            draws++
            if (draws <= failures) throw SQLException("Concurrent update in table \"BILL_NUMBER_SEQUENCE\"", "90131")
            return delegate.increment(period)
        }
    }

    private fun billService(numbers: ConflictingNumbers): BillServiceImpl {
        val engine = GlobalContext.get().get<DatabaseEngine>()
        return BillServiceRig.billService(mapOf(BillNumberAllocator::class.java to BillNumberAllocator(numbers, engine)))
    }

    private class Sale(
        val employeeId: String,
        val request: BillDto.CreateBillRequestDto,
    )

    private fun TestDbScope.seedSale(): Sale {
        val admin = seed.admin(employeeNumber = "RTRY_A", username = "rtry_a")
        val cash = seed.paymentType("Bar_RTRY", isCash = true)
        val vat19 = seed.defaultVatRates().first()
        val tws = seed.tableWithSession("RTRY_1", owner = admin.id)
        val category = seed.category("RTRY Cat")
        val product = seed.product(category.id, "RTRY Product", "RTRY_1", "4.5000")
        seed.terminal(deviceId, "RTRY-CLIENT")
        val itemId = seed.orderLine(tws.sessionId, product.id, vat19, "4.50")
        return Sale(
            employeeId = admin.id.toString(),
            request =
                BillDto.CreateBillRequestDto(
                    tableSessionId = tws.sessionId,
                    orderItems = listOf(itemId),
                    billAmount = "4.50",
                    tips = "0.00",
                    payments = listOf(PaymentDto.PaymentRequest("4.50", cash.id)),
                ),
        )
    }

    private class AuditRow(
        val entityId: String,
        val changesSummary: String?,
    )

    /** The CREATE_BILL audit rows, by id. */
    private fun TestDbScope.createBillRows(): List<AuditRow> =
        sql.rows("SELECT entity_id, changes_summary FROM transaction_audit_log WHERE operation = 'CREATE_BILL' ORDER BY id").map {
            AuditRow(it["entity_id"] as String, it["changes_summary"] as String?)
        }

    @Test
    fun `a conflict a retry resolves writes one SUCCESS row and no FAILED row`() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            val sale = db.seedSale()
            val repository = ConflictingNumbers(BillNumberSequenceRepositoryImpl(db.engine), failures = CONFLICTS)

            val reply = runBlocking { billService(repository).createBill(sale.employeeId, deviceId, sale.request) }

            assertTrue(repository.draws > CONFLICTS, "the harness must have conflicted and then drawn a number")
            assertEquals(1L, db.sql.long("SELECT count(*) FROM bill WHERE id = ?", reply.billId), "the bill exists")
            val rows = db.createBillRows()
            assertEquals(
                listOf(reply.billId.toString()),
                rows.map { it.entityId },
                "one row, for the bill that was created — no FAILED row for a retried attempt: " +
                    rows.map { "${it.entityId}/${it.changesSummary}" },
            )
            assertTrue(
                rows
                    .single()
                    .changesSummary
                    .orEmpty()
                    .startsWith("SUCCESS"),
                rows.single().changesSummary,
            )
        }

    @Test
    fun `a conflict that never resolves writes exactly one FAILED row and answers 409`() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            val sale = db.seedSale()
            val repository = ConflictingNumbers(BillNumberSequenceRepositoryImpl(db.engine), failures = Int.MAX_VALUE)

            val e =
                assertFailsWith<PosException> {
                    runBlocking { billService(repository).createBill(sale.employeeId, deviceId, sale.request) }
                }

            assertEquals(PosErrorCode.BILL_NUMBER_COLLISION, e.code)
            val rows = db.createBillRows()
            assertEquals(1, rows.size, "the final outcome is audited once, not once per attempt: ${rows.map { it.changesSummary }}")
            assertTrue(
                rows
                    .single()
                    .changesSummary
                    .orEmpty()
                    .startsWith("FAILED"),
                rows.single().changesSummary,
            )
        }

    private companion object {
        const val CONFLICTS = 3
    }
}
