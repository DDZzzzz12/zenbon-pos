package org.example.project.features.salesinvoice

import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.invoicing.settledBillForInvoicing
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.nio.file.Files
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Half-commit regressions #5 and #6 (nested-transaction hazard audit, H3c and H3d): a §14 issue or
 * Gutschrift either commits whole or rolls back whole when the configuration refresh nested inside it
 * fails.
 *
 * Both run in one legacy `dbQuery` and archive their PDF from inside it; the PDF code reads the
 * storage path, which on a cold cache refreshes the configuration through a nested `tx.run`. That
 * `tx.run` joins the caller's transaction, so an `SQLException` in it rolls the caller's connection
 * back (the status change and the number draw), while the manager swallows the error and the caller
 * carries on: the archived document and its link commit without the invoice they belong to, and the
 * number on that PDF is drawn again by the next issue. [FailingConfigRefresh] injects exactly that
 * failure. Shaped like `GeneratedDocumentHalfCommitTest`.
 *
 * Observed on H2 before ecr's root fix (`ExposedTransactor.run` now runs a nested call directly in the
 * open transaction, no nested `dbQuery`): the **issue** half committed (the invoice stayed a draft with
 * no number, but its archived PDF and `document_id` committed and the call returned success). The
 * **cancellation** did not: after the rollback the Gutschrift entity no longer existed, the next write
 * to it threw `EntityNotFoundException`, and that rolled the whole cancellation back. Both now pin that
 * the call commits whole.
 *
 * On TestDb since step 5 S4j, i.e. on PostgreSQL with the production engine instead of the Exposed bridge; the former
 * `SalesInvoiceHalfCommitPostgresTest` subclass, which ran these two scenarios on PostgreSQL over the bridge, is gone
 * (this class now is that run). The injected refresh failure throws from inside `tx.run` without sending a statement,
 * so it does not abort the PostgreSQL transaction.
 */
@Tag("testdb")
@DisplayName("Sales invoice issue and cancel are never half committed by a failing configuration refresh")
class SalesInvoiceHalfCommitTest {
    private val buyer = InvoiceBuyer(name = "Musterfirma GmbH", street = "Industriestr. 5", zip = "10117", city = "Berlin")

    /** What the database holds for one invoice and the numbering around it. */
    private data class State(
        val status: SalesInvoiceStatus,
        val number: String?,
        val documentId: Long?,
        val corrections: Int,
        val numbersDrawn: Long,
        val archived: Int,
        val orphanArchived: Int,
    )

    /** The call's outcome as text; the returned entity is not read outside a transaction. */
    private fun describe(result: Result<*>): String = result.exceptionOrNull()?.let { "threw $it" } ?: "returned"

    private fun service(): SalesInvoiceService = GlobalContext.get().get()

    private fun config(): FailingConfigRefresh = GlobalContext.get().get<IShopConfigurationManager>() as FailingConfigRefresh

    private lateinit var db: TestDbScope

    private fun scenario(check: suspend () -> Unit) {
        val root = Files.createTempDirectory("sales-invoice-half-commit").toFile()
        try {
            testDbApp(
                setupData = { it.seed.settledBillForInvoicing() },
                overrides = listOf(module { single<IShopConfigurationManager> { FailingConfigRefresh(root) } }),
            ) { _, scope ->
                db = scope
                check()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun issuer(): UUID = db.seed.admin(employeeNumber = "HC001", username = "halfcommit").id

    private suspend fun draft(): Long {
        val billId = db.sql.long("SELECT min(id) FROM bill")
        return service().createFromBill(billId, buyer, null).id
    }

    private fun state(invoiceId: Long): State {
        val row = db.sql.rows("SELECT status, invoice_number, document_id FROM sales_invoice WHERE id = ?", invoiceId).single()
        val referenced = db.sql.longs("SELECT document_id FROM sales_invoice WHERE document_id IS NOT NULL").toSet()
        val archived = db.sql.longs("SELECT id FROM documents WHERE file_type = ?", "OUTGOING_INVOICE")
        return State(
            status = SalesInvoiceStatus.valueOf(row["status"] as String),
            number = row["invoice_number"] as String?,
            documentId = (row["document_id"] as Number?)?.toLong(),
            corrections = db.sql.long("SELECT count(*) FROM sales_invoice WHERE preceding_sales_invoice_id = ?", invoiceId).toInt(),
            numbersDrawn = db.sql.long("SELECT coalesce(sum(next_value), 0) FROM ar_number_sequence"),
            archived = archived.size,
            orphanArchived = archived.count { it !in referenced },
        )
    }

    @Test
    fun `an issue whose PDF storage refresh fails commits whole or not at all`() {
        scenario {
            val issuedBy = issuer()
            val invoiceId = draft()
            val before = state(invoiceId)

            config().failNextRefresh = true
            val outcome = describe(runCatching { service().issue(invoiceId, issuedBy) })
            val after = state(invoiceId)

            val whole =
                after.status == SalesInvoiceStatus.ISSUED &&
                    after.number != null &&
                    after.documentId != null &&
                    after.archived == before.archived + 1
            val none =
                after.status == SalesInvoiceStatus.DRAFT &&
                    after.number == null &&
                    after.documentId == null &&
                    after.archived == before.archived &&
                    after.numbersDrawn == before.numbersDrawn
            println("SalesInvoiceHalfCommitTest: before=$before after=$after outcome=$outcome")
            assertTrue(whole || none, "half committed: before=$before after=$after outcome=$outcome")
            assertEquals(0, after.orphanArchived, "an archived invoice PDF without its invoice: $after")

            // Whatever the first attempt left, a healthy issue must not reuse a number already on a PDF.
            if (none) service().issue(invoiceId, issuedBy)
            val final = state(invoiceId)
            assertEquals(SalesInvoiceStatus.ISSUED, final.status)
            assertEquals(1, final.archived - before.archived, "one archived PDF per issued number: $final")
            assertEquals(0, final.orphanArchived, "no archived PDF without its invoice: $final")
        }
    }

    @Test
    fun `a cancellation whose Gutschrift storage refresh fails commits whole or not at all`() {
        scenario {
            val issuedBy = issuer()
            val invoiceId = draft()
            service().issue(invoiceId, issuedBy)
            val before = state(invoiceId)
            assertEquals(SalesInvoiceStatus.ISSUED, before.status, "premise: the original is issued")

            config().failNextRefresh = true
            val outcome = describe(runCatching { service().cancel(invoiceId, issuedBy, "Falscher Empfänger") })
            val after = state(invoiceId)

            val whole =
                after.status == SalesInvoiceStatus.CANCELLED &&
                    after.corrections == 1 &&
                    after.archived == before.archived + 1 &&
                    after.numbersDrawn == before.numbersDrawn + 1
            val none =
                after.status == SalesInvoiceStatus.ISSUED &&
                    after.corrections == 0 &&
                    after.archived == before.archived &&
                    after.numbersDrawn == before.numbersDrawn
            println("SalesInvoiceHalfCommitTest: before=$before after=$after outcome=$outcome")
            assertTrue(whole || none, "half committed: before=$before after=$after outcome=$outcome")
            assertEquals(0, after.orphanArchived, "an archived Gutschrift PDF without its Gutschrift: $after")
        }
    }
}
