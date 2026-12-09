package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.salesinvoice.SalesInvoiceDto
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceService
import org.example.project.testutils.seed.fiscal.transactionAuditRows
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The success row of `CANCEL_SALES_INVOICE` names the §14 correction document in the original invoice's audit
 * trail: its `after_state` is the Gutschrift as the entity's `toString()` rendered it before the cancellation moved to
 * records — `SalesInvoice(id=<gutschrift id>, number=<its number>, status=ISSUED)`, byte for byte. The audit-log
 * screen shows that text to the operator.
 *
 * On TestDb since step 5 S4j (plain-SQL reads, the archive in a temp storage directory).
 */
@Tag("testdb")
@DisplayName("A cancellation's audit row names the Gutschrift exactly as before")
class SalesInvoiceCancelAuditStateTest {
    private fun service(): SalesInvoiceService = GlobalContext.get().get()

    private fun draft(): Long =
        runBlocking {
            service().createStandaloneAsDto(
                SalesInvoiceDto.CreateStandaloneRequestDto(
                    buyerName = "Musterfirma GmbH",
                    buyerStreet = "Industriestr. 5",
                    buyerZip = "10117",
                    buyerCity = "Berlin",
                    buyerCountry = "DE",
                    serviceDate = "2026-08-16T10:00:00",
                    lines =
                        listOf(
                            SalesInvoiceDto.StandaloneLineInputDto(
                                itemName = "Raummiete",
                                quantity = "1",
                                grossUnitPrice = "119.00",
                                vatRate = "19.00",
                            ),
                        ),
                ),
                createdBy = null,
            )
        }.id

    @Test
    fun `the success row's after_state is the Gutschrift's id, number and ISSUED status`() {
        invoicingTestApp(setupData = { it.seed.shop() }) { _, db ->
            val employee = db.seed.admin(employeeNumber = "AUD007", username = "auditstate").id
            val id = draft()
            runBlocking { service().issue(id, employee) }

            runBlocking { service().cancel(id, cancelledBy = employee, reason = "Tippfehler") }

            val credit = db.sql.rows("SELECT id, invoice_number FROM sales_invoice WHERE preceding_sales_invoice_id = ?", id).single()
            val creditId = (credit["id"] as Number).toLong()
            val creditNumber = assertNotNull(credit["invoice_number"] as String?)
            val row = db.transactionAuditRows().single { it.operation == "CANCEL_SALES_INVOICE" }
            assertEquals("SalesInvoice(id=$creditId, number=$creditNumber, status=ISSUED)", row.afterState)
        }
    }
}
