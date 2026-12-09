package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.transactionAuditRows
import org.example.project.testutils.seed.invoicing.appSalesInvoiceService
import org.example.project.testutils.seed.invoicing.completeDraftSalesInvoice
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * T9-12: cancelling an issued outgoing invoice is a § 14 correction and must leave a
 * `CANCEL_SALES_INVOICE` row in `transaction_audit_log` — on success naming the original invoice,
 * and on a refusal as a FAILED row. Before the fix neither was written.
 *
 * A file of its own rather than more methods on [SalesInvoiceServiceTest], so the audit guard does
 * not collide with parallel work on that class's issue/cancel fixtures.
 *
 * On TestDb since step 5 S4j: the draft is written as rows, the audit rows are read with plain SQL
 * (`transactionAuditRows`), the archive goes to a temp storage directory.
 */
@Tag("testdb")
@DisplayName("Sales-invoice cancellation is audited (T9-12)")
class SalesInvoiceCancelAuditTest {
    private fun service() = appSalesInvoiceService()

    private fun TestDbScope.issuer(): UUID = seed.admin(employeeNumber = "ISS001", username = "issuer").id

    private fun scenario(block: TestDbScope.() -> Unit) = invoicingTestApp(setupData = { it.seed.shop() }) { _, db -> db.block() }

    @Test
    fun `a cancellation writes a CANCEL_SALES_INVOICE row naming the original invoice and who cancelled`() {
        scenario {
            val id = seed.completeDraftSalesInvoice()
            val employee = issuer()
            runBlocking { service().issue(id, employee) }

            runBlocking { service().cancel(id, cancelledBy = employee, reason = "Tippfehler") }

            val row = transactionAuditRows().single { it.operation == "CANCEL_SALES_INVOICE" }
            assertEquals("SALES_INVOICE", row.entityType)
            assertEquals(id.toString(), row.entityId)
            assertEquals(employee.toString(), row.employeeId)
        }
    }

    @Test
    fun `a refused cancellation still leaves a failed audit row naming the invoice`() {
        scenario {
            val id = seed.completeDraftSalesInvoice()

            assertFailsWith<PosException> { runBlocking { service().cancel(id, issuer(), "Tippfehler") } }

            val row = transactionAuditRows().single { it.operation == "CANCEL_SALES_INVOICE" }
            // E2E 2026-09-27: the refused row said entity_id "FAILED", so an auditor reading the
            // invoice's trail never found the attempt. The id is the invoice; the failure is
            // carried by the entity name and the ERROR reason, as on every failed row.
            assertEquals(id.toString(), row.entityId)
            assertEquals("Operation failed due to error", row.entityName)
            assertTrue(row.reason.orEmpty().startsWith("ERROR: "), row.reason)
        }
    }
}
