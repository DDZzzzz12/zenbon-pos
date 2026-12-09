package org.example.project.features.salesinvoice

import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.error.PosErrorCode
import org.example.project.features.salesinvoice.domain.service.StandaloneInvoiceContent
import org.example.project.features.salesinvoice.domain.service.StandaloneLineContent
import org.example.project.features.salesinvoice.domain.service.StandaloneVatRowContent
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Tag("testdb")
class SalesInvoiceDraftEditTest {
    private lateinit var repo: TestDbSalesInvoices
    private lateinit var db: TestDbScope

    /** A fresh TestDb database with one shop; [block] gets the shop's id. */
    private fun scenario(block: (Long) -> Unit) =
        TestDbScope.open().use { scope ->
            db = scope
            repo = TestDbSalesInvoices(scope)
            block(scope.seed.shop().shopId)
        }

    private fun content(lines: List<StandaloneLineContent> = listOf(line())) =
        StandaloneInvoiceContent(
            buyerName = "Musterfirma GmbH",
            buyerVatId = null,
            buyerStreet = "Industriestr. 5",
            buyerZip = "10117",
            buyerCity = "Berlin",
            buyerCountry = null,
            buyerEmail = null,
            serviceDate = currentTimeStamp(),
            dueDate = null,
            paymentTermsText = null,
            notes = null,
            lines = lines,
            vatRows = listOf(StandaloneVatRowContent(BigDecimal("19.00"), "S", BigDecimal("100.0000"), BigDecimal("19.0000"))),
            lineNetTotal = BigDecimal("100.0000"),
            taxTotal = BigDecimal("19.0000"),
            taxInclusiveTotal = BigDecimal("119.0000"),
        )

    private fun line(name: String = "Raummiete") =
        StandaloneLineContent(
            itemName = name,
            itemDescription = null,
            quantity = BigDecimal.ONE,
            unitCode = "C62",
            grossUnitPrice = BigDecimal("119.0000"),
            netUnitPrice = BigDecimal("100.0000"),
            lineNetAmount = BigDecimal("100.0000"),
            vatRate = BigDecimal("19.00"),
            vatCategoryCode = "S",
            vatAmount = BigDecimal("19.0000"),
            lineGrossAmount = BigDecimal("119.0000"),
        )

    private fun draft(shop: Long) =
        repo.createDraft(
            shopId = shop,
            revenueOrigin = RevenueOrigin.STANDALONE,
            buyerName = "Musterfirma GmbH",
            issueDate = currentTimeStamp(),
            serviceDate = currentTimeStamp(),
        )

    @Test
    fun `replaceDraftContent replaces lines and breakdown and updates the totals`() {
        scenario { shopId ->
            val invoice = draft(shopId)
            repo.replaceDraftContent(invoice, content())

            val stored = repo.find(invoice)
            assertEquals("Musterfirma GmbH", stored.buyer.name)
            assertEquals(1, repo.lineNames(invoice).size)
            assertEquals(1L, repo.vatRowCount(invoice))
            assertEquals(0, BigDecimal("119.0000").compareTo(stored.totals.taxInclusiveTotal!!))
            assertEquals("Raummiete", repo.lineNames(invoice).first())
        }
    }

    @Test
    fun `replaceDraftContent replaces the previous content rather than appending`() {
        scenario { shopId ->
            val invoice = draft(shopId)
            repo.replaceDraftContent(invoice, content(listOf(line(), line(name = "Frühstück"))))
            repo.replaceDraftContent(invoice, content(listOf(line(name = "Nur noch eine"))))

            assertEquals(listOf<String?>("Nur noch eine"), repo.lineNames(invoice))
            assertEquals(1L, repo.vatRowCount(invoice))
        }
    }

    @Test
    fun `replaceDraftContent on an ISSUED invoice is refused, called directly on the repository`() {
        scenario { shopId ->
            val invoice = draft(shopId)
            repo.markIssued(invoice, invoiceNumber = "RG-2027-00001", issuedBy = null)

            val error = assertFailsWith<PosException> { repo.replaceDraftContent(invoice, content()) }
            assertEquals(PosErrorCode.SALES_INVOICE_IMMUTABLE, error.code)
            assertEquals(0, repo.lineNames(invoice).size, "the refused edit must not have landed")
        }
    }

    @Test
    fun `a cancelled invoice is not listed as open`() {
        scenario { shopId ->
            val shop = shopId
            val invoice = draft(shop)
            repo.replaceDraftContent(invoice, content())
            repo.markIssued(invoice, invoiceNumber = "RG-2027-00001", issuedBy = null)
            repo.markCancelled(invoice, cancelledBy = null, reason = "storno")

            val (_, total) = repo.list(status = null, invoiceTypeCode = null, open = true, overdue = false, limit = 50, offset = 0)
            assertEquals(0L, total)
        }
    }

    @Test
    fun `overdue alone implies open, so a draft is never returned`() {
        scenario { shopId ->
            val shop = shopId
            val plainDraft = draft(shop)
            repo.replaceDraftContent(plainDraft, content())
            // A draft that is also "overdue" in the naive reading — old, but not issued.
            val (_, total) =
                repo.list(
                    status = null,
                    invoiceTypeCode = null,
                    open = false,
                    overdue = true,
                    limit = 50,
                    offset = 0,
                )
            assertEquals(0L, total, "an overdue-only request must not degrade to an unfiltered list")
        }
    }

    @Test
    fun `an overdue-only request returns only overdue issued invoices`() {
        scenario { shopId ->
            val shop = shopId
            val overdue = draft(shop)
            repo.replaceDraftContent(overdue, content())
            repo.markIssued(overdue, invoiceNumber = "RG-2027-00001", issuedBy = null)
            db.seed.rows.update("sales_invoice", mapOf("due_date" to kotlinx.datetime.LocalDateTime(2020, 1, 1, 0, 0)), mapOf("id" to overdue.id))
            val notOverdue = draft(shop)
            repo.replaceDraftContent(notOverdue, content())
            repo.markIssued(notOverdue, invoiceNumber = "RG-2027-00002", issuedBy = null)
            db.seed.rows.update("sales_invoice", mapOf("due_date" to kotlinx.datetime.LocalDateTime(2099, 1, 1, 0, 0)), mapOf("id" to notOverdue.id))

            val (page, total) =
                repo.list(
                    status = null,
                    invoiceTypeCode = null,
                    open = false,
                    overdue = true,
                    limit = 50,
                    offset = 0,
                )
            assertEquals(1L, total)
            assertEquals(listOf("RG-2027-00001"), page.map { it.invoiceNumber })
        }
    }

    @Test
    fun `an issued STANDALONE draft is listed as open`() {
        scenario { shopId ->
            val shop = shopId
            val invoice = draft(shop)
            repo.replaceDraftContent(invoice, content())
            repo.markIssued(invoice, invoiceNumber = "RG-2027-00001", issuedBy = null)

            val (page, total) = repo.list(status = null, invoiceTypeCode = null, open = true, overdue = false, limit = 50, offset = 0)
            assertEquals(1L, total)
            assertEquals(invoice.id, page.single().id)
        }
    }
}
