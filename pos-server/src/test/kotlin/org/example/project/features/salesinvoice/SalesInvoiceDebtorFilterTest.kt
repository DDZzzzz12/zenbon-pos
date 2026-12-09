package org.example.project.features.salesinvoice

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.debtorRow
import org.example.project.testutils.seed.documents.partnerRow
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * `debtorId` narrows the sales-invoice list to one customer.
 *
 * The Debitoren detail pane shows a debtor's recent invoices, and it must not do that by fetching a
 * page of all invoices and filtering it: the list is paged newest-first, so a debtor whose last
 * invoice is older than the page would show as having none.
 */
@Tag("testdb")
class SalesInvoiceDebtorFilterTest {
    private lateinit var repo: TestDbSalesInvoices
    private lateinit var db: TestDbScope
    private var shopId = 0L

    /** A debtor role with its party (`partner_id` is non-null); its id and the party's name. */
    private class Debtor(
        val id: Long,
        val name: String,
    )

    private fun debtor(name: String): Debtor = Debtor(db.seed.debtorRow(shopId, db.seed.partnerRow(shopId, name, createdAt = currentTimeStamp())), name)

    private fun invoice(
        number: String,
        day: Int,
        forDebtor: Debtor?,
    ): Long =
        db.seed.rows.insert(
            "sales_invoice",
            "shop_id" to shopId,
            "revenue_origin" to RevenueOrigin.STANDALONE,
            "buyer_name" to (forDebtor?.name ?: "Laufkundschaft"),
            "debtor_id" to forDebtor?.id,
            "issue_date" to LocalDateTime(2027, 1, day, 10, 0),
            "service_date" to LocalDateTime(2027, 1, day, 10, 0),
            "invoice_number" to number,
            "status" to SalesInvoiceStatus.ISSUED,
            "invoice_type_code" to "380",
            "tax_inclusive_total" to BigDecimal("28.3000"),
            "created_at" to currentTimeStamp(),
        )

    @Test
    fun `debtorId returns only that debtor's invoices`() {
        TestDbScope.open().use { scope ->
            db = scope
            repo = TestDbSalesInvoices(scope)
            shopId = scope.seed.shop().shopId
            val acme = debtor("Acme GmbH")
            val other = debtor("Andere GmbH")
            invoice("RG-2027-00001", day = 1, forDebtor = acme)
            invoice("RG-2027-00002", day = 2, forDebtor = other)
            invoice("RG-2027-00003", day = 3, forDebtor = acme)

            val (page, total) = repo.list(null, null, false, false, acme.id, 50, 0)

            assertEquals(2L, total)
            assertEquals(listOf("RG-2027-00003", "RG-2027-00001"), page.map { it.invoiceNumber })
        }
    }

    @Test
    fun `an invoice with no debtor is never returned by a debtor filter`() {
        TestDbScope.open().use { scope ->
            db = scope
            repo = TestDbSalesInvoices(scope)
            shopId = scope.seed.shop().shopId
            val acme = debtor("Acme GmbH")
            invoice("RG-2027-00001", day = 1, forDebtor = acme)
            invoice("RG-2027-00002", day = 2, forDebtor = null)

            assertEquals(1L, repo.list(null, null, false, false, acme.id, 50, 0).second)
        }
    }

    @Test
    fun `a null debtorId is not a filter`() {
        TestDbScope.open().use { scope ->
            db = scope
            repo = TestDbSalesInvoices(scope)
            shopId = scope.seed.shop().shopId
            val acme = debtor("Acme GmbH")
            invoice("RG-2027-00001", day = 1, forDebtor = acme)
            invoice("RG-2027-00002", day = 2, forDebtor = null)

            assertEquals(2L, repo.list(null, null, false, false, null, 50, 0).second)
        }
    }

    @Test
    fun `debtorId composes with the status filter rather than replacing it`() {
        TestDbScope.open().use { scope ->
            db = scope
            repo = TestDbSalesInvoices(scope)
            shopId = scope.seed.shop().shopId
            val acme = debtor("Acme GmbH")
            invoice("RG-2027-00001", day = 1, forDebtor = acme)
            val cancelled = invoice("RG-2027-00002", day = 2, forDebtor = acme)
            db.seed.rows.update("sales_invoice", mapOf("status" to SalesInvoiceStatus.CANCELLED), mapOf("id" to cancelled))

            val issued = repo.list(SalesInvoiceStatus.ISSUED, null, false, false, acme.id, 50, 0)
            assertEquals(1L, issued.second)
            assertEquals("RG-2027-00001", issued.first.single().invoiceNumber)
        }
    }

    @Test
    fun `an unknown debtor id returns nothing rather than everything`() {
        TestDbScope.open().use { scope ->
            db = scope
            repo = TestDbSalesInvoices(scope)
            shopId = scope.seed.shop().shopId
            invoice("RG-2027-00001", day = 1, forDebtor = debtor("Acme GmbH"))

            assertEquals(0L, repo.list(null, null, false, false, 999_999L, 50, 0).second)
        }
    }
}
