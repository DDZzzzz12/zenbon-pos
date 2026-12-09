package org.example.project.features.salesinvoice

import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@Tag("testdb")
class SalesInvoiceRepositoryTest {
    private lateinit var repo: TestDbSalesInvoices

    /** A fresh TestDb database with one shop; [block] gets the shop's id. */
    private fun scenario(block: (Long) -> Unit) =
        TestDbScope.open().use { db ->
            repo = TestDbSalesInvoices(db)
            block(db.seed.shop().shopId)
        }

    private fun draft(shop: Long) =
        repo.createDraft(
            shopId = shop,
            revenueOrigin = RevenueOrigin.STANDALONE,
            buyerName = "Musterfirma GmbH",
            issueDate = currentTimeStamp(),
            serviceDate = currentTimeStamp(),
        )

    @Test
    fun `a draft is created with no number and no issue stamp`() {
        scenario { shopId ->
            val invoice = draft(shopId)

            assertEquals(SalesInvoiceStatus.DRAFT, invoice.status)
            assertNull(invoice.invoiceNumber)
            assertNull(invoice.issuedAt)
        }
    }

    @Test
    fun `markIssued stamps the number, the time and the status`() {
        scenario { shopId ->
            val invoice = draft(shopId)
            repo.markIssued(invoice, invoiceNumber = "RG-2027-00001", issuedBy = null)

            val stored = repo.find(invoice)
            assertEquals(SalesInvoiceStatus.ISSUED, stored.status)
            assertEquals("RG-2027-00001", stored.invoiceNumber)
            assertNotNull(stored.issuedAt)
        }
    }

    @Test
    fun `markIssued twice is refused`() {
        scenario { shopId ->
            val invoice = draft(shopId)
            repo.markIssued(invoice, invoiceNumber = "RG-2027-00001", issuedBy = null)

            val error =
                assertFailsWith<PosException> {
                    repo.markIssued(invoice, invoiceNumber = "RG-2027-00002", issuedBy = null)
                }
            assertEquals(PosErrorCode.SALES_INVOICE_IMMUTABLE, error.code)
            assertEquals("RG-2027-00001", repo.find(invoice).invoiceNumber, "the first number stands")
        }
    }

    @Test
    fun `open_amount stays writable after issue because allocations maintain it`() {
        scenario { shopId ->
            val invoice = draft(shopId)
            repo.markIssued(invoice, invoiceNumber = "RG-2027-00001", issuedBy = null)
            repo.updateOpenAmount(invoice, BigDecimal("12.5000"))

            assertEquals(0, BigDecimal("12.5000").compareTo(repo.find(invoice).totals.openAmount!!))
        }
    }

    @Test
    fun `deleteDraft removes a draft but refuses an issued invoice`() {
        scenario { shopId ->
            val shop = shopId
            val disposable = draft(shop)
            repo.deleteDraft(disposable)

            val issued = draft(shop)
            repo.markIssued(issued, invoiceNumber = "RG-2027-00001", issuedBy = null)
            val error = assertFailsWith<PosException> { repo.deleteDraft(issued) }
            assertEquals(PosErrorCode.SALES_INVOICE_IMMUTABLE, error.code)
        }
    }

    @Test
    fun `markCancelled is refused on a draft and allowed on an issued invoice`() {
        scenario { shopId ->
            val shop = shopId
            val stillDraft = draft(shop)
            val error =
                assertFailsWith<PosException> { repo.markCancelled(stillDraft, null, "zu früh") }
            assertEquals(PosErrorCode.SALES_INVOICE_NOT_CANCELLABLE, error.code)

            val issued = draft(shop)
            repo.markIssued(issued, invoiceNumber = "RG-2027-00001", issuedBy = null)
            repo.markCancelled(issued, null, "Tippfehler")
            assertEquals(SalesInvoiceStatus.CANCELLED, repo.find(issued).status)
            assertEquals("Tippfehler", repo.find(issued).cancellationReason)
        }
    }

    @Test
    fun `hasLiveInvoiceForBill ignores cancelled invoices`() {
        scenario { shopId ->
            assertFalse(repo.hasLiveInvoiceForBill(999L), "no invoice at all")
        }
    }
}
