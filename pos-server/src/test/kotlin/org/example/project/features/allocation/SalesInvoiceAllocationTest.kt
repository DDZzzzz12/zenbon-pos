package org.example.project.features.allocation

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.allocation.AllocationDto
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.allocation
import org.example.project.testutils.seed.accounting.allocationService
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A STANDALONE invoice is open from birth; a credit payment against it must close it the same way a
 * debit payment closes a supplier invoice.
 */
@Tag("testdb")
@DisplayName("SALES_INVOICE allocation")
class SalesInvoiceAllocationTest : AccountingScopeTest() {
    private val service by lazy {
        seed.allocationService()
    }

    private fun setup() {
        seed.manager()
    }

    private fun request(
        transactionId: Long,
        salesInvoiceId: Long,
        amount: String,
    ) = AllocationDto.CreateRequestDto(
        sourceKind = "BANK_TRANSACTION",
        targetKind = "SALES_INVOICE",
        amount = amount,
        bankTransactionId = transactionId,
        salesInvoiceId = salesInvoiceId,
    )

    @Test
    fun `a credit against a STANDALONE invoice reduces its open amount`() {
        setup()
        val (tx, invoiceId) =
            tx {
                alloc.newResolvedBankTransaction(BigDecimal("119.0000")).id to
                    alloc.newSalesInvoice(BigDecimal("119.0000")).id
            }

        val response = runBlocking { service.create(request(tx, invoiceId, "119.00"), "tester") }

        assertEquals("SALES_INVOICE", response.allocation.targetKind)
        assertEquals(invoiceId, response.allocation.salesInvoiceId)
        assertEquals("RG-2027-00001", response.allocation.salesInvoiceNumber)
        assertEquals(0, BigDecimal("0.0000").compareTo(BigDecimal(response.targetOpenAmount!!)), "119 - 119 = 0")
        tx {
            assertEquals(0, BigDecimal.ZERO.compareTo(fx.salesInvoices.findById(invoiceId)!!.openAmount))
        }
    }

    /**
     * Slice 4c, the **bank route**: a receivable opened at the till is cleared by the bank credit
     * through the machinery 4b-2 already shipped — no new allocation code, and deliberately **no
     * DSFinV-K Vorgang**.
     *
     * DSFinV-K Tz. 3.4 puts the payment of a receivable *"wahlweise über ein nachgelagertes System
     * oder in der Kasse"*, and `Forderungsaufloesung` describes a clearing recorded **at the
     * register**. A bank credit is the downstream-system case: it never touches the Kasse, so
     * synthesising a Vorgang for it would invent a register transaction that never happened —
     * unsigned, and belonging to no Kassenabschluss. It reaches the books through the AR ledger and
     * the Debitoren export (4d) instead.
     */
    @Test
    fun `a credit clears a POS_RECEIVABLE invoice opened at the till`() {
        setup()
        val (tx, invoiceId) =
            tx {
                alloc.newResolvedBankTransaction(BigDecimal("80.0000")).id to
                    alloc
                        .newSalesInvoice(
                            gross = BigDecimal("80.0000"),
                            number = "RG-2027-00009",
                            origin = RevenueOrigin.POS_RECEIVABLE,
                        ).id
            }

        val response = runBlocking { service.create(request(tx, invoiceId, "80.00"), "tester") }

        assertEquals("SALES_INVOICE", response.allocation.targetKind)
        assertEquals(
            0,
            BigDecimal("0.0000").compareTo(BigDecimal(response.targetOpenAmount!!)),
            "the receivable is settled by the credit",
        )
        tx {
            val invoice = fx.salesInvoices.findById(invoiceId)!!
            assertEquals(RevenueOrigin.POS_RECEIVABLE, invoice.revenueOrigin, "origin is untouched by clearing")
            assertEquals(0, BigDecimal.ZERO.compareTo(invoice.openAmount))
        }
    }

    /** The picker must offer a till-opened receivable, or the operator cannot reach it in Zuordnung. */
    @Test
    fun `the open-sales-invoice picker lists a POS_RECEIVABLE invoice`() {
        setup()
        val invoiceId =
            tx {
                alloc
                    .newSalesInvoice(
                        gross = BigDecimal("80.0000"),
                        number = "RG-2027-00010",
                        origin = RevenueOrigin.POS_RECEIVABLE,
                    ).id
            }

        val open = runBlocking { service.openSalesInvoices(debtorId = null, limit = 50, offset = 0) }

        assertEquals(
            listOf(invoiceId),
            open.items.map { it.salesInvoiceId },
            "an ISSUED invoice with a positive residual qualifies whatever opened it",
        )
    }

    @Test
    fun `an over-allocation goes negative, never clamped`() {
        setup()
        val (tx, invoiceId) =
            tx {
                alloc.newResolvedBankTransaction(BigDecimal("200.0000")).id to
                    alloc.newSalesInvoice(BigDecimal("119.0000")).id
            }

        runBlocking { service.create(request(tx, invoiceId, "120.00"), "tester") }

        tx {
            assertEquals(0, BigDecimal("-1.0000").compareTo(fx.salesInvoices.findById(invoiceId)!!.openAmount))
        }
    }

    @Test
    fun `a missing sales invoice is a 404, not a silent null`() {
        setup()
        val tx =
            tx {
                alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id
            }

        val error =
            assertFailsWith<PosException> {
                runBlocking { service.create(request(tx, 999_999L, "1.00"), "tester") }
            }
        assertEquals(PosErrorCode.RESOURCE_NOT_FOUND, error.code)
    }

    @Test
    fun `a DRAFT sales invoice is refused as a target`() {
        setup()
        val (tx, invoiceId) =
            tx {
                alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id to
                    salesInvoiceWithStatus(SalesInvoiceStatus.DRAFT, "119.0000")
            }

        val error =
            assertFailsWith<PosException> {
                runBlocking { service.create(request(tx, invoiceId, "10.00"), "tester") }
            }
        assertEquals(PosErrorCode.ALLOCATION_TARGET_NOT_OPEN, error.code)

        tx {
            val invoice = fx.salesInvoices.findById(invoiceId)!!
            assertEquals(0, BigDecimal("119.0000").compareTo(invoice.openAmount), "a refused allocation must not touch the residual")
        }
    }

    @Test
    fun `a CANCELLED sales invoice is refused as a target`() {
        setup()
        val (tx, invoiceId) =
            tx {
                alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id to
                    salesInvoiceWithStatus(SalesInvoiceStatus.CANCELLED, "119.0000")
            }

        val error =
            assertFailsWith<PosException> {
                runBlocking { service.create(request(tx, invoiceId, "10.00"), "tester") }
            }
        assertEquals(PosErrorCode.ALLOCATION_TARGET_NOT_OPEN, error.code)
    }

    /** A sales invoice in a caller-chosen status — the ISSUED fixture is [alloc.newSalesInvoice]. */
    private fun salesInvoiceWithStatus(
        status: SalesInvoiceStatus,
        gross: String,
    ): Long {
        val issued = alloc.newSalesInvoice(BigDecimal(gross))
        fx.salesInvoices.update(issued.id) { this.status = status }
        return issued.id
    }
}
