package org.example.project.features.allocation

import kotlinx.datetime.LocalDateTime
import org.example.project.features.allocation.data.service.AllocationWriter
import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.allocation.domain.models.NewAllocation
import org.example.project.features.allocation.domain.repository.AllocationQueueRepository
import org.example.project.features.contract.domain.models.ContractInstalmentStatus
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.DbInvoice
import org.example.project.testutils.seed.accounting.allocation
import org.example.project.testutils.seed.accounting.changed
import org.example.project.testutils.seed.accounting.instalment
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The queue's semantics, at the level they are actually decided: SQL.
 *
 * The first test is the important one. Nothing sets `open_amount` on insert — neither `:accounting-banking`'s
 * parser nor `ParsedInvoiceWriter` — so a plain `open_amount > 0` filter would look correct on the
 * day V94 ran and then silently stop listing everything imported afterwards.
 */
@Tag("testdb")
@DisplayName("Allocation queue queries")
class AllocationQueueRepositoryTest : AccountingScopeTest() {
    private val queue by lazy { repository<AllocationQueueRepository>() }
    private val writer by lazy { repository<AllocationWriter>() }

    private fun setup() {
        seed.manager()
    }

    @Test
    fun `a freshly inserted transaction with a null residual is in the queue at its full amount`() {
        setup()
        val id =
            tx {
                alloc.newResolvedBankTransaction(BigDecimal("120.5000")).id
            }

        tx {
            val rows = queue.queue(unassignedOnly = true, bookedFrom = null, limit = 50, offset = 0)
            val row = rows.single { it.id == id }
            assertEquals(null, row.openAmount, "nothing should have written a residual yet")
            assertEquals(0, BigDecimal("120.5000").compareTo(row.amount))
            assertEquals(1L, queue.countQueue(unassignedOnly = true, bookedFrom = null))
        }
    }

    @Test
    fun `a transaction on an unresolved statement never enters the queue`() {
        setup()
        tx { alloc.newBankTransaction(BigDecimal("40.0000")) }

        tx {
            assertTrue(queue.queue(unassignedOnly = true, bookedFrom = null, limit = 50, offset = 0).isEmpty())
            assertEquals(0L, queue.countQueue(unassignedOnly = true, bookedFrom = null))
            assertEquals(0L, queue.countQueue(unassignedOnly = false, bookedFrom = null))
        }
    }

    @Test
    fun `a fully allocated transaction leaves the unassigned queue but stays in ALLE`() {
        setup()
        val ids =
            tx {
                val tx = alloc.newResolvedBankTransaction(BigDecimal("100.0000"))
                val invoice = alloc.newInvoice(BigDecimal("100.0000"))
                writer.allocate(
                    NewAllocation(
                        sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                        targetKind = AllocationTargetKind.INVOICE,
                        amount = BigDecimal("100.0000"),
                        matchedBy = AllocationMatchedBy.MANUAL,
                        bankTransactionId = tx.id,
                        invoiceId = invoice.id,
                    ),
                )
                tx.id to invoice.id
            }

        tx {
            assertEquals(0L, queue.countQueue(unassignedOnly = true, bookedFrom = null))
            assertEquals(1L, queue.countQueue(unassignedOnly = false, bookedFrom = null))
            assertEquals(
                ids.first,
                queue
                    .queue(unassignedOnly = false, bookedFrom = null, limit = 50, offset = 0)
                    .single()
                    .id,
            )
        }
    }

    @Test
    fun `a partly allocated transaction stays in the queue`() {
        setup()
        tx {
            val tx = alloc.newResolvedBankTransaction(BigDecimal("100.0000"))
            val invoice = alloc.newInvoice(BigDecimal("60.0000"))
            writer.allocate(
                NewAllocation(
                    sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                    targetKind = AllocationTargetKind.INVOICE,
                    amount = BigDecimal("60.0000"),
                    matchedBy = AllocationMatchedBy.MANUAL,
                    bankTransactionId = tx.id,
                    invoiceId = invoice.id,
                ),
            )
        }

        tx {
            val row = queue.queue(unassignedOnly = true, bookedFrom = null, limit = 50, offset = 0).single()
            assertEquals(0, BigDecimal("40.0000").compareTo(row.openAmount))
        }
    }

    @Test
    fun `a freshly parsed invoice with a null residual is an open invoice at its gross`() {
        setup()
        val id = tx { alloc.newInvoice(BigDecimal("250.0000")).id }

        tx {
            val open = queue.openInvoices(supplierId = null, overdueAsOf = null, bookedFrom = null, limit = 50, offset = 0)
            assertEquals(listOf(id), open.map { it.id })
            assertEquals(null, open.single().openAmount, "nothing should have written a residual yet")
            assertEquals(0, BigDecimal("250.0000").compareTo(open.single().header.taxInclusiveTotal))
            assertEquals(1L, queue.countOpenInvoices(supplierId = null, overdueAsOf = null, bookedFrom = null))
        }
    }

    @Test
    fun `an invoice with no total at all is not an open invoice`() {
        setup()
        tx {
            fx.invoices.insert {
                invoiceNumber = "RE-NO-TOTAL"
                createdAt = currentTimeStamp()
            }
        }

        tx {
            assertEquals(0L, queue.countOpenInvoices(supplierId = null, overdueAsOf = null, bookedFrom = null))
        }
    }

    @Test
    fun `an invoice marked paid is not an open invoice`() {
        setup()
        tx {
            val invoice = alloc.newInvoice(BigDecimal("80.0000"))
            fx.bookings.insert {
                this.invoiceId = invoice.id
                paidAt = currentTimeStamp()
            }
        }

        tx {
            assertEquals(0L, queue.countOpenInvoices(supplierId = null, overdueAsOf = null, bookedFrom = null))
        }
    }

    /**
     * Paging over an undeterministic order can repeat or skip a row, and every fixture invoice here
     * has a NULL `due_date` — so without an explicit NULLS position and a tiebreaker the order is
     * whatever the engine happens to return, and it differs between engines.
     */
    @Test
    fun `open invoices come back due-date first, undated last, then by id`() {
        setup()
        val expected =
            tx {
                val early =
                    alloc.newInvoice(BigDecimal("10.0000"), "RE-EARLY").changed {
                        dueDate = LocalDateTime(2026, 1, 5, 0, 0)
                    }
                val late =
                    alloc.newInvoice(BigDecimal("20.0000"), "RE-LATE").changed {
                        dueDate = LocalDateTime(2026, 9, 30, 0, 0)
                    }
                val undatedFirst = alloc.newInvoice(BigDecimal("30.0000"), "RE-UNDATED-1")
                val undatedSecond = alloc.newInvoice(BigDecimal("40.0000"), "RE-UNDATED-2")
                listOf(early, late, undatedFirst, undatedSecond).map { it.id }
            }

        tx {
            assertEquals(
                expected,
                queue.openInvoices(supplierId = null, overdueAsOf = null, bookedFrom = null, limit = 50, offset = 0).map { it.id },
            )
        }
    }

    @Test
    fun `an invoice due before the cutoff is overdue`() {
        setup()
        val id =
            tx {
                alloc
                    .newInvoice(BigDecimal("100.0000"))
                    .changed { dueDate = LocalDateTime(2026, 3, 1, 0, 0) }
                    .id
            }

        tx {
            val cutoff = LocalDateTime(2026, 3, 15, 0, 0)
            assertEquals(
                listOf(id),
                queue
                    .openInvoices(supplierId = null, overdueAsOf = cutoff, bookedFrom = null, limit = 50, offset = 0)
                    .map { it.id },
            )
            assertEquals(1L, queue.countOpenInvoices(supplierId = null, overdueAsOf = cutoff, bookedFrom = null))
        }
    }

    @Test
    fun `overdue means due before the start of today - due today and later is not overdue`() {
        setup()
        val yesterday =
            tx {
                alloc
                    .newInvoice(BigDecimal("1.0000"), "RE-GESTERN")
                    .changed { dueDate = LocalDateTime(2026, 3, 14, 0, 0) }
                    .id
            }
        tx {
            alloc.newInvoice(BigDecimal("1.0000"), "RE-HEUTE").changed { dueDate = LocalDateTime(2026, 3, 15, 0, 0) }
            alloc.newInvoice(BigDecimal("1.0000"), "RE-HEUTE-ABEND").changed { dueDate = LocalDateTime(2026, 3, 15, 18, 0) }
            alloc.newInvoice(BigDecimal("1.0000"), "RE-MORGEN").changed { dueDate = LocalDateTime(2026, 3, 16, 0, 0) }
        }

        tx {
            // "now" is mid-afternoon on the 15th: only the invoice due on the 14th is late.
            val now = LocalDateTime(2026, 3, 15, 14, 30)
            assertEquals(1L, queue.countOpenInvoices(supplierId = null, overdueAsOf = now, bookedFrom = null))
            assertEquals(
                listOf(yesterday),
                queue.openInvoices(supplierId = null, overdueAsOf = now, bookedFrom = null, limit = 50, offset = 0).map { it.id },
            )
            assertEquals(setOf(yesterday), queue.overdueInvoiceIdsAmong(listOf(yesterday), now, null))
            // The very same instant at 00:00 on the due day still does not make it late.
            assertEquals(1L, queue.countOpenInvoices(supplierId = null, overdueAsOf = LocalDateTime(2026, 3, 15, 0, 0), bookedFrom = null))
            assertEquals(0L, queue.countOpenInvoices(supplierId = null, overdueAsOf = LocalDateTime(2026, 3, 14, 23, 59), bookedFrom = null))
            assertEquals(4L, queue.countOpenInvoices(supplierId = null, overdueAsOf = null, bookedFrom = null))
        }
    }

    @Test
    fun `an invoice due after the cutoff is open but not overdue`() {
        setup()
        tx {
            alloc
                .newInvoice(BigDecimal("100.0000"))
                .changed { dueDate = LocalDateTime(2026, 4, 1, 0, 0) }
        }

        tx {
            val cutoff = LocalDateTime(2026, 3, 15, 0, 0)
            assertEquals(1L, queue.countOpenInvoices(supplierId = null, overdueAsOf = null, bookedFrom = null))
            assertEquals(0L, queue.countOpenInvoices(supplierId = null, overdueAsOf = cutoff, bookedFrom = null))
        }
    }

    @Test
    fun `an invoice with no due date is open but never overdue`() {
        setup()
        tx { alloc.newInvoice(BigDecimal("100.0000")) }

        tx {
            assertEquals(1L, queue.countOpenInvoices(supplierId = null, overdueAsOf = null, bookedFrom = null))
            assertEquals(
                0L,
                queue.countOpenInvoices(
                    supplierId = null,
                    overdueAsOf = LocalDateTime(2099, 1, 1, 0, 0),
                    bookedFrom = null,
                ),
                "an unknown due date must not be reported as late",
            )
        }
    }

    @Test
    fun `a paid invoice is never overdue`() {
        setup()
        tx {
            val invoice =
                alloc
                    .newInvoice(BigDecimal("100.0000"))
                    .changed { dueDate = LocalDateTime(2026, 3, 1, 0, 0) }
            fx.bookings.insert {
                this.invoiceId = invoice.id
                paidAt = currentTimeStamp()
            }
        }

        tx {
            assertEquals(
                0L,
                queue.countOpenInvoices(
                    supplierId = null,
                    overdueAsOf = LocalDateTime(2026, 3, 15, 0, 0),
                    bookedFrom = null,
                ),
            )
        }
    }

    @Test
    fun `allocations are looked up for many transactions in one query`() {
        setup()
        val ids =
            tx {
                val first = alloc.newResolvedBankTransaction(BigDecimal("100.0000"))
                val second = alloc.newResolvedBankTransaction(BigDecimal("70.0000"))
                val invoice = alloc.newInvoice(BigDecimal("30.0000"))
                writer.allocate(
                    NewAllocation(
                        sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                        targetKind = AllocationTargetKind.INVOICE,
                        amount = BigDecimal("30.0000"),
                        matchedBy = AllocationMatchedBy.MANUAL,
                        bankTransactionId = first.id,
                        invoiceId = invoice.id,
                    ),
                )
                listOf(first.id, second.id)
            }

        tx {
            val byTransaction = queue.allocationsForTransactions(ids)
            assertEquals(setOf(ids.first()), byTransaction.keys)
            assertEquals(1, byTransaction.getValue(ids.first()).size)
        }
    }

    @Test
    fun `an over-allocated invoice is overpaid and is no longer an open invoice`() {
        setup()
        val id =
            tx {
                val tx = alloc.newResolvedBankTransaction(BigDecimal("120.0000"))
                val invoice = alloc.newInvoice(BigDecimal("100.0000"))
                writer.allocate(
                    NewAllocation(
                        sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                        targetKind = AllocationTargetKind.INVOICE,
                        amount = BigDecimal("120.0000"),
                        matchedBy = AllocationMatchedBy.MANUAL,
                        bankTransactionId = tx.id,
                        invoiceId = invoice.id,
                    ),
                )
                invoice.id
            }

        tx {
            val overpaid = queue.overpaidInvoices(bookedFrom = null, limit = 50, offset = 0)
            assertEquals(listOf(id), overpaid.map { it.id })
            assertEquals(0, BigDecimal("-20.0000").compareTo(overpaid.single().openAmount))
            assertEquals(1L, queue.countOverpaidInvoices(bookedFrom = null))
            // The point of the bucket: it had disappeared from every other list.
            assertEquals(0L, queue.countOpenInvoices(supplierId = null, overdueAsOf = null, bookedFrom = null))
        }
    }

    @Test
    fun `an invoice with a null residual is not overpaid`() {
        setup()
        tx { alloc.newInvoice(BigDecimal("250.0000")) }

        tx {
            // NULL means no allocation has been computed, which is the opposite of overpaid.
            // What is pinned here is that a residual that was never computed is not an
            // overpayment — only what the allocations actually did can put an invoice in
            // this bucket.
            assertTrue(queue.overpaidInvoices(bookedFrom = null, limit = 50, offset = 0).isEmpty())
            assertEquals(0L, queue.countOverpaidInvoices(bookedFrom = null))
        }
    }

    /**
     * Three rules in one fixture, because each of them ships green on its own: the bucket is ordered
     * most-overpaid-first (a NULLS/tiebreaker-free order differs between engines), an
     * ordinary open invoice is not in it at all, and the Buchungsbeginn drops an invoice issued
     * before the cut-off while keeping an undated one — an inverted null rule would otherwise pass.
     */
    @Test
    fun `overpaid invoices come back most overpaid first and honour the Buchungsbeginn`() {
        setup()
        val ids =
            tx {
                // The less overpaid invoice is inserted FIRST, so the expected order below
                // disagrees with the insertion order rather than restating it. Note this alone
                // does not make the assertion bite on an index-ordered plan: `open_amount` is indexed, so dropping
                // the ORDER BY still returns these rows residual-ascending there. The assertion
                // is against Postgres and against a future unindexed plan.
                // No issue date at all: we cannot show it is out of scope, so it stays in.
                val undated = alloc.newInvoice(BigDecimal("100.0000"), "RE-OVERPAID-UNDATED")
                overpay(undated, BigDecimal("120.0000"))
                val early = alloc.newInvoice(BigDecimal("100.0000"), "RE-OVERPAID-EARLY")
                early.changed { issueDate = LocalDateTime(2026, 1, 10, 0, 0) }
                overpay(early, BigDecimal("150.0000"))
                // An ordinary open invoice — never part of this bucket.
                alloc.newInvoice(BigDecimal("80.0000"), "RE-STILL-OPEN")
                early.id to undated.id
            }

        tx {
            val all = queue.overpaidInvoices(bookedFrom = null, limit = 50, offset = 0)
            assertEquals(
                listOf(ids.first, ids.second),
                all.map { it.id },
                "the more negative residual (-50) must lead the less negative one (-20)",
            )
            assertEquals(0, BigDecimal("-50.0000").compareTo(all.first().openAmount))
            assertEquals(0, BigDecimal("-20.0000").compareTo(all.last().openAmount))
            assertEquals(2L, queue.countOverpaidInvoices(bookedFrom = null))

            val bookedFrom = LocalDateTime(2026, 2, 1, 0, 0)
            val inScope = queue.overpaidInvoices(bookedFrom = bookedFrom, limit = 50, offset = 0)
            assertEquals(
                listOf(ids.second),
                inScope.map { it.id },
                "the pre-cutoff invoice drops out, the undated one stays",
            )
            assertEquals(1L, queue.countOverpaidInvoices(bookedFrom = bookedFrom))
        }
    }

    /** Over-allocates [invoice] through the real write path, so the residual is the one production computes. */
    private fun overpay(
        invoice: DbInvoice,
        amount: BigDecimal,
    ) {
        val tx = alloc.newResolvedBankTransaction(amount)
        writer.allocate(
            NewAllocation(
                sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                targetKind = AllocationTargetKind.INVOICE,
                amount = amount,
                matchedBy = AllocationMatchedBy.MANUAL,
                bankTransactionId = tx.id,
                invoiceId = invoice.id,
            ),
        )
    }

    /**
     * The instalment twin of the first test in this file: nothing writes `open_amount` on insert, so
     * a NULL residual must mean the whole expectation is still open rather than that it is settled.
     */
    @Test
    fun `an instalment with a null residual is open at its expected amount`() {
        setup()
        val id = tx { alloc.newInstalment(expected = BigDecimal("450.0000")).id }

        tx {
            val open = queue.openInstalments(bookedFrom = null, limit = 50, offset = 0)
            assertEquals(listOf(id), open.map { it.id })
            assertEquals(null, open.single().openAmount, "nothing should have written a residual yet")
            assertEquals(0, BigDecimal("450.0000").compareTo(open.single().expectedAmount))
            assertEquals(1L, queue.countOpenInstalments(bookedFrom = null))
        }
    }

    @Test
    fun `a settled instalment is not open`() {
        setup()
        tx {
            val tx = alloc.newResolvedBankTransaction(BigDecimal("450.0000"))
            val instalment = alloc.newInstalment(expected = BigDecimal("450.0000"))
            writer.allocate(
                NewAllocation(
                    sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                    targetKind = AllocationTargetKind.CONTRACT_INSTALMENT,
                    amount = BigDecimal("450.0000"),
                    matchedBy = AllocationMatchedBy.MANUAL,
                    bankTransactionId = tx.id,
                    contractInstalmentId = instalment.id,
                ),
            )
        }

        tx {
            assertTrue(queue.openInstalments(bookedFrom = null, limit = 50, offset = 0).isEmpty())
            assertEquals(0L, queue.countOpenInstalments(bookedFrom = null))
        }
    }

    /**
     * The residual is deliberately left positive, so the "still open" half of the predicate passes
     * and only the `WAIVED` clause can keep the row out. A waived instalment is money the operator
     * has decided will never arrive — offering it as a target would invite an assignment that
     * contradicts that decision.
     */
    @Test
    fun `a waived instalment is not offered as a target`() {
        setup()
        tx {
            alloc.newInstalment(expected = BigDecimal("450.0000")).changed {
                openAmount = BigDecimal("450.0000")
                status = ContractInstalmentStatus.WAIVED.name
            }
        }

        tx {
            assertTrue(queue.openInstalments(bookedFrom = null, limit = 50, offset = 0).isEmpty())
            assertEquals(0L, queue.countOpenInstalments(bookedFrom = null))
        }
    }

    /**
     * A variable obligation whose amount nobody has stated yet is not a figure we can offer as a
     * target: with both `expected_amount` and `open_amount` NULL there is nothing to coalesce to,
     * and treating the pair as "open" would list a debt of unknown size on the picker.
     */
    @Test
    fun `an instalment with no expected amount is not offered as a target`() {
        setup()
        tx {
            alloc.newInstalment(expected = null).changed { openAmount = null }
        }

        tx {
            assertTrue(queue.openInstalments(bookedFrom = null, limit = 50, offset = 0).isEmpty())
            assertEquals(0L, queue.countOpenInstalments(bookedFrom = null))
        }
    }

    @Test
    fun `the Buchungsbeginn filters instalments by due date`() {
        setup()
        // Unlike the invoice list, there is no undated-row case to make an exception for:
        // `contract_instalment.due_date` is NOT NULL, so the `issue_date IS NULL` escape hatch
        // of `openInvoiceCondition` has no analogue here.
        val expected =
            tx {
                alloc.newInstalment(
                    expected = BigDecimal("100.0000"),
                    dueDate = LocalDateTime(2026, 1, 5, 0, 0),
                    name = "Miete Januar",
                )
                alloc
                    .newInstalment(
                        expected = BigDecimal("100.0000"),
                        dueDate = LocalDateTime(2026, 9, 30, 0, 0),
                        name = "Miete September",
                    ).id
            }

        tx {
            val bookedFrom = LocalDateTime(2026, 2, 1, 0, 0)
            assertEquals(
                listOf(expected),
                queue.openInstalments(bookedFrom = bookedFrom, limit = 50, offset = 0).map { it.id },
            )
            assertEquals(1L, queue.countOpenInstalments(bookedFrom = bookedFrom))
            assertEquals(2L, queue.countOpenInstalments(bookedFrom = null))
        }
    }

    @Test
    fun `an exactly settled invoice is neither open nor overpaid`() {
        setup()
        tx {
            val tx = alloc.newResolvedBankTransaction(BigDecimal("100.0000"))
            val invoice = alloc.newInvoice(BigDecimal("100.0000"))
            writer.allocate(
                NewAllocation(
                    sourceKind = AllocationSourceKind.BANK_TRANSACTION,
                    targetKind = AllocationTargetKind.INVOICE,
                    amount = BigDecimal("100.0000"),
                    matchedBy = AllocationMatchedBy.MANUAL,
                    bankTransactionId = tx.id,
                    invoiceId = invoice.id,
                ),
            )
        }

        tx {
            assertEquals(0L, queue.countOpenInvoices(supplierId = null, overdueAsOf = null, bookedFrom = null))
            assertEquals(0L, queue.countOverpaidInvoices(bookedFrom = null), "zero is settled, not overpaid")
        }
    }
}
