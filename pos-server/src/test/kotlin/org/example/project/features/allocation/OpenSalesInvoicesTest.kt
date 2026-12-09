package org.example.project.features.allocation

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.features.allocation.domain.repository.AllocationQueueRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.allocation
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The AR open-item picker: which STANDALONE invoices the Zuordnung editor can settle.
 *
 * The lifecycle is the gate — `sales_invoice` has no `paid_at`, so `status = ISSUED` is what makes a
 * row a live obligation, and `POS_SETTLED`/`CANCELLED` rows never qualify.
 */
@Tag("testdb")
@DisplayName("Open sales invoices")
class OpenSalesInvoicesTest : AccountingScopeTest() {
    private val queue by lazy { repository<AllocationQueueRepository>() }

    private fun setup() {
        seed.manager()
    }

    private var numberCounter = 0

    private fun issued(
        gross: String,
        open: String? = gross,
        status: SalesInvoiceStatus = SalesInvoiceStatus.ISSUED,
        origin: RevenueOrigin = RevenueOrigin.STANDALONE,
    ): Long =
        fx.salesInvoices
            .insert {
                this.shopId =
                    seededShopId
                this.revenueOrigin = origin
                this.status = status
                numberCounter += 1
                this.invoiceNumber = "RG-2027-${String.format("%05d", numberCounter)}"
                this.buyerName = "Musterfirma GmbH"
                this.issueDate = currentTimeStamp()
                this.serviceDate = currentTimeStamp()
                this.taxInclusiveTotal = BigDecimal(gross)
                this.amountDue = BigDecimal(gross)
                this.openAmount = open?.let { BigDecimal(it) }
            }.id

    @Test
    fun `an issued STANDALONE invoice with a positive residual is listed`() {
        setup()
        val id = tx { issued("119.0000") }

        tx {
            val rows = queue.openSalesInvoices(debtorId = null, overdueAsOf = null, bookedFrom = null, limit = 50, offset = 0)
            assertEquals(listOf(id), rows.map { it.id })
            assertEquals(1L, queue.countOpenSalesInvoices(debtorId = null, overdueAsOf = null, bookedFrom = null))
        }
    }

    @Test
    fun `a null residual coalesces to the amount due`() {
        setup()
        val id = tx { issued("80.0000", open = null) }

        tx {
            val rows = queue.openSalesInvoices(debtorId = null, overdueAsOf = null, bookedFrom = null, limit = 50, offset = 0)
            assertEquals(listOf(id), rows.map { it.id }, "a NULL residual means nobody computed it, not that it is settled")
        }
    }

    @Test
    fun `a POS_SETTLED invoice never qualifies`() {
        setup()
        tx { issued("80.0000", open = "0.0000", origin = RevenueOrigin.POS_SETTLED) }

        tx {
            assertTrue(queue.openSalesInvoices(debtorId = null, overdueAsOf = null, bookedFrom = null, limit = 50, offset = 0).isEmpty())
        }
    }

    @Test
    fun `a CANCELLED invoice never qualifies`() {
        setup()
        tx { issued("80.0000", status = SalesInvoiceStatus.CANCELLED) }

        tx {
            assertTrue(queue.openSalesInvoices(debtorId = null, overdueAsOf = null, bookedFrom = null, limit = 50, offset = 0).isEmpty())
        }
    }

    @Test
    fun `a fully settled invoice leaves the open list`() {
        setup()
        val id = tx { issued("80.0000", open = "0.0000") }

        tx {
            assertTrue(queue.openSalesInvoices(debtorId = null, overdueAsOf = null, bookedFrom = null, limit = 50, offset = 0).none { it.id == id })
        }
    }

    @Test
    fun `the debtorId filter narrows`() {
        setup()
        val debtorId =
            tx {
                fx.debtors
                    .insert {
                        // `partner_id` is non-null: the debtor role row needs a party.
                        this.partnerId =
                            fx.partners
                                .insert {
                                    this.shopId =
                                        seededShopId
                                    this.name = "Musterfirma GmbH"
                                }.id
                        this.shopId =
                            seededShopId
                    }.id
            }
        val id = tx { issued("80.0000") }

        tx {
            val rows = queue.openSalesInvoices(debtorId = debtorId, overdueAsOf = null, bookedFrom = null, limit = 50, offset = 0)
            assertEquals(emptyList<Long>(), rows.map { it.id }, "no invoice is linked to this debtor yet")
            val all = queue.openSalesInvoices(debtorId = null, overdueAsOf = null, bookedFrom = null, limit = 50, offset = 0)
            assertEquals(listOf(id), all.map { it.id })
        }
    }

    @Test
    fun `an outgoing invoice is overdue only after its due day`() {
        setup()
        val yesterday = tx { issued("10.0000").also { dueOf(it, LocalDateTime(2026, 3, 14, 0, 0)) } }
        tx {
            issued("10.0000").also { dueOf(it, LocalDateTime(2026, 3, 15, 0, 0)) }
            issued("10.0000").also { dueOf(it, LocalDateTime(2026, 3, 16, 0, 0)) }
        }

        tx {
            val now = LocalDateTime(2026, 3, 15, 12, 0)
            assertEquals(1L, queue.countOpenSalesInvoices(debtorId = null, overdueAsOf = now, bookedFrom = null))
            assertEquals(
                listOf(yesterday),
                queue.openSalesInvoices(debtorId = null, overdueAsOf = now, bookedFrom = null, limit = 50, offset = 0).map { it.id },
            )
        }
    }

    private fun dueOf(
        id: Long,
        due: LocalDateTime,
    ) {
        fx.salesInvoices.update(id) { dueDate = due }
    }
}
