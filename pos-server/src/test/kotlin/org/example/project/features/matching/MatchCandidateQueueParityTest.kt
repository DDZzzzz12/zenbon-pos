package org.example.project.features.matching

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.allocation.domain.repository.AllocationQueueRepository
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.matching.data.repository.MatchCandidateRepositoryImpl
import org.example.project.features.matching.data.service.InvoiceCandidate
import org.example.project.features.matching.data.service.MatchFactsGatherer
import org.example.project.features.matching.data.service.SalesInvoiceCandidate
import org.example.project.features.matching.data.service.eligibleCandidates
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceRecord
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Proves that the match gatherer offers exactly the candidates the allocation queue calls open, on
 * every residual pattern: `open_amount` positive/zero/negative/NULL × `amount_due` positive/zero/NULL ×
 * `tax_inclusive_total` positive/zero/NULL, a paid booking, the Buchungsbeginn edges and the order.
 *
 * The expected side is the allocation queue (`AllocationQueue.sq`'s open pages) mapped the way the gatherer
 * maps it today, restated here; the actual side is the gatherer (`MatchCandidates.sq`). Both queries write
 * the "still open" predicates as `OpenResidual`'s fragments (`ResidualPredicateSpellingTest` pins the text);
 * this test pins what the text does not: the filters, the Buchungsbeginn edges, the order and the candidate
 * mapping. The instalment leg compares with the answer the frozen Exposed DSL (the gatherer's original
 * `settleableInstalmentRows`) gave on H2 for this seed, recorded in [SETTLEABLE_INSTALMENT_ORDER] (step 5 S4p):
 * its "settleable" rule (active contract, `open_amount` NULL or positive) is not the queue's, so there is no
 * queue query to compare it with.
 *
 * Rows are written with raw table inserts (`AccountingTables`), on TestDb.
 */
@Tag("testdb")
@DisplayName("Match candidates equal the allocation queue's")
class MatchCandidateQueueParityTest : AccountingScopeTest() {
    private val stamp = LocalDateTime(2026, 3, 1, 10, 0)

    private val bookedFromEdges = listOf(null, LocalDate(2026, 2, 1))

    private val openAmounts = listOf("50.0000", "0.0000", "-5.0000", null)
    private val amountsDue = listOf("40.0000", "0.0000", null)
    private val grossTotals = listOf("30.0000", "0.0000", null)

    /** Every residual pattern, in a fixed order. */
    private val residualPatterns: List<Triple<String?, String?, String?>> =
        openAmounts.flatMap { open -> amountsDue.flatMap { due -> grossTotals.map { gross -> Triple(open, due, gross) } } }

    private val issueDates =
        listOf(
            null,
            LocalDateTime(2026, 1, 31, 23, 59),
            LocalDateTime(2026, 2, 1, 0, 0),
            LocalDateTime(2026, 2, 1, 10, 0),
            LocalDateTime(2026, 3, 1, 0, 0),
        )

    /** Two equal due dates, so the order's id tiebreak is exercised. */
    private val dueDates = listOf(null, LocalDateTime(2026, 4, 1, 0, 0), LocalDateTime(2026, 4, 1, 0, 0), LocalDateTime(2026, 5, 1, 0, 0))

    private val queue by lazy { repository<AllocationQueueRepository>() }

    private fun gatherer(): MatchFactsGatherer =
        MatchFactsGatherer(MatchCandidateRepositoryImpl(repository<DatabaseEngine>()), repository<BankStatementRecordRepository>())

    private fun partner(name: String): Long =
        fx.partners
            .insert {
                shopId = seededShopId
                this.name = name
                normalizedName = name.lowercase()
                createdAt = stamp
            }.id

    private fun supplier(name: String): Long = fx.suppliers.insert { partnerId = partner(name) }.id

    private fun debtor(name: String): Long =
        fx.debtors
            .insert {
                shopId = seededShopId
                partnerId = partner(name)
                createdAt = stamp
            }.id

    /** One DEBIT entry on a statement resolved to an account: the transaction the gatherer is asked about. */
    private fun debitTransaction(): Long {
        val account =
            fx.bankAccounts.insert {
                shopId = seededShopId
                iban = "DE89370400440532013000"
                createdAt = stamp
            }
        val statement =
            fx.statements.insert {
                bankAccountId = account.id
                accountIban = "DE89370400440532013000"
                createdAt = stamp
            }
        return fx.transactions
            .insert {
                statementId = statement.id
                bookingDate = LocalDateTime(2026, 6, 3, 0, 0)
                valueDate = LocalDateTime(2026, 6, 3, 0, 0)
                amount = BigDecimal("50.0000")
                creditDebit = "DEBIT"
            }.id
    }

    @Suppress("LongParameterList")
    private fun invoice(
        number: String,
        supplierId: Long?,
        residual: Triple<String?, String?, String?>,
        issueDate: LocalDateTime?,
        dueDate: LocalDateTime?,
    ): Long =
        fx.invoices
            .insert {
                invoiceNumber = number
                paymentReference = "VZ-$number"
                this.supplierId = supplierId
                openAmount = residual.first?.let(::BigDecimal)
                amountDue = residual.second?.let(::BigDecimal)
                taxInclusiveTotal = residual.third?.let(::BigDecimal)
                this.issueDate = issueDate
                this.dueDate = dueDate
                createdAt = stamp
            }.id

    private fun booking(
        invoiceId: Long,
        paidAt: LocalDateTime?,
    ) {
        fx.bookings.insert {
            this.invoiceId = invoiceId
            this.paidAt = paidAt
        }
    }

    /** Today's mapping in `MatchFactsGatherer.openInvoiceCandidates`, restated. */
    private fun InvoiceRecord.toCandidate(): InvoiceCandidate =
        InvoiceCandidate(
            id = id,
            invoiceNumber = header.invoiceNumber,
            paymentReference = header.paymentReference,
            supplierId = supplierId,
            issueDate = header.issueDate?.date,
            openAmount = openAmount ?: header.amountDue ?: header.taxInclusiveTotal,
            dueDate = header.dueDate?.date,
        )

    /** Today's mapping in `MatchFactsGatherer.openSalesInvoiceCandidates`, restated. */
    private fun SalesInvoiceRecord.toCandidate(): SalesInvoiceCandidate =
        SalesInvoiceCandidate(
            id = id,
            invoiceNumber = invoiceNumber,
            paymentReference = paymentReference,
            debtorId = debtorId,
            issueDate = issueDate.date,
            openAmount = totals.openAmount ?: totals.amountDue ?: totals.taxInclusiveTotal,
            dueDate = dueDate?.date,
        )

    @Test
    fun `invoice candidates equal the queue's on every residual pattern`() {
        val suppliers = listOf(supplier("Metro AG"), null, supplier("Selgros GmbH"))
        residualPatterns.forEachIndexed { i, residual ->
            invoice("RE-$i", suppliers[i % suppliers.size], residual, issueDates[i % issueDates.size], dueDates[i % dueDates.size])
        }
        // An open invoice on every Buchungsbeginn edge and both due-date shapes.
        issueDates.forEachIndexed { i, issued ->
            dueDates.forEachIndexed { j, due ->
                invoice("RE-EDGE-$i-$j", suppliers[(i + j) % suppliers.size], Triple("10.0000", null, null), issued, due)
            }
        }
        val open = Triple("25.0000", "25.0000", "25.0000")
        booking(invoice("RE-PAID", suppliers[0], open, issueDates[4], dueDates[1]), paidAt = stamp)
        booking(invoice("RE-BOOKED-UNPAID", suppliers[0], open, issueDates[4], dueDates[1]), paidAt = null)
        val transactionId = debitTransaction()

        bookedFromEdges.forEach { bookedFrom ->
            val expected =
                eligibleCandidates(
                    queue.openInvoices(null, null, bookedFrom?.atTime(0, 0), OPEN_LIMIT, 0).map { it.toCandidate() },
                    bookedFrom,
                )
            val actual = gatherer().gather(transactionId, bookedFrom)!!.invoiceCandidates

            assertTrue(expected.isNotEmpty(), "the seed must leave open invoices for bookedFrom=$bookedFrom")
            assertEquals(expected.map { it.copy(openAmount = null) }, actual.map { it.copy(openAmount = null) }, "bookedFrom=$bookedFrom")
            assertSameAmounts(expected.map { it.openAmount }, actual.map { it.openAmount }, "bookedFrom=$bookedFrom")
        }
    }

    @Test
    fun `sales-invoice candidates equal the queue's on every residual pattern`() {
        val debtors = listOf(debtor("Kunde Eins"), null, debtor("Kunde Zwei"))
        val issued = issueDates.filterNotNull()
        var n = 0
        SalesInvoiceStatus.entries.forEach { status ->
            residualPatterns.forEachIndexed { i, residual ->
                salesInvoice("AR-${n++}", status, debtors[i % debtors.size], residual, issued[i % issued.size], dueDates[i % dueDates.size])
            }
        }
        val transactionId = debitTransaction()

        bookedFromEdges.forEach { bookedFrom ->
            val expected = queue.openSalesInvoices(null, null, bookedFrom?.atTime(0, 0), OPEN_LIMIT, 0).map { it.toCandidate() }
            val actual = gatherer().gather(transactionId, bookedFrom)!!.salesInvoiceCandidates

            assertTrue(expected.isNotEmpty(), "the seed must leave open sales invoices for bookedFrom=$bookedFrom")
            assertEquals(expected.map { it.copy(openAmount = null) }, actual.map { it.copy(openAmount = null) }, "bookedFrom=$bookedFrom")
            assertSameAmounts(expected.map { it.openAmount }, actual.map { it.openAmount }, "bookedFrom=$bookedFrom")
        }
    }

    @Suppress("LongParameterList")
    private fun salesInvoice(
        number: String,
        status: SalesInvoiceStatus,
        debtorId: Long?,
        residual: Triple<String?, String?, String?>,
        issueDate: LocalDateTime,
        dueDate: LocalDateTime?,
    ) {
        fx.salesInvoices.insert {
            shopId = seededShopId
            invoiceNumber = number
            this.status = status
            revenueOrigin = RevenueOrigin.STANDALONE
            this.debtorId = debtorId
            buyerName = "Gast $number"
            this.issueDate = issueDate
            serviceDate = issueDate
            this.dueDate = dueDate
            paymentReference = "VZ-$number"
            openAmount = residual.first?.let(::BigDecimal)
            amountDue = residual.second?.let(::BigDecimal)
            taxInclusiveTotal = residual.third?.let(::BigDecimal)
            createdAt = stamp
        }
    }

    @Test
    fun `settleable instalments in today's order`() {
        val supplierId = supplier("Vermieter KG")
        val contracts =
            listOf(true, false, true).mapIndexed { i, active ->
                fx.contracts
                    .insert {
                        shopId = seededShopId
                        this.supplierId = if (i == 2) null else supplierId
                        name = "Vertrag $i"
                        interval = "MONTHLY"
                        dueDay = 1
                        startDate = LocalDateTime(2026, 1, 1, 0, 0)
                        expectedAmount = BigDecimal("100.0000")
                        isActive = active
                        sepaMandateId = "MANDAT-$i"
                        createdAt = stamp
                    }.id
            }
        val instalmentOpenAmounts = listOf(null, "0.0000", "-1.0000", "0.0001", "100.0000")
        // `(contract_id, due_date)` is unique, so each contract's dates differ; the contracts
        // share the same dates, which gives the order equal due dates across contracts.
        // The instalments' creation order (1-based) is the id the recorded order below names.
        contracts.forEach { contract ->
            instalmentOpenAmounts.forEachIndexed { i, open ->
                (0 until 4).forEach { j ->
                    val k = i * 4 + j
                    fx.instalments.insert {
                        contractId = contract
                        dueDate = LocalDateTime(2026, 1 + k % 12, 1 + k / 12, 0, 0)
                        expectedAmount = if ((i + j) % 2 == 0) null else BigDecimal("99.0000")
                        openAmount = open?.let(::BigDecimal)
                        createdAt = stamp
                    }
                }
            }
        }
        val transactionId = debitTransaction()

        bookedFromEdges.forEach { bookedFrom ->
            val actual = gatherer().gather(transactionId, bookedFrom)!!.contractCandidates.map { it.instalmentId }
            assertEquals(SETTLEABLE_INSTALMENT_ORDER, actual, "bookedFrom=$bookedFrom")
        }
    }

    private fun assertSameAmounts(
        expected: List<BigDecimal?>,
        actual: List<BigDecimal?>,
        message: String,
    ) {
        assertEquals(expected.size, actual.size, message)
        expected.zip(actual).forEachIndexed { i, (e, a) ->
            assertTrue(e == null && a == null || e != null && a != null && e.compareTo(a) == 0, "$message: amount $i is $a, expected $e")
        }
    }

    private companion object {
        const val OPEN_LIMIT = 500

        /**
         * The ids the frozen Exposed DSL returned for the instalment seed above, in its order (due date DESC, id DESC),
         * recorded from an H2 run of the old test on 2026-11-22 (step 5 S4p). The ids are the creation order of a fresh
         * database (1-based), so they are the same on TestDb.
         */
        val SETTLEABLE_INSTALMENT_ORDER: List<Long> =
            listOf(60L, 20L, 59L, 19L, 58L, 18L, 57L, 17L, 56L, 16L, 44L, 4L, 55L, 15L, 43L, 3L, 54L, 14L, 42L, 2L, 53L, 13L, 41L, 1L)
    }
}
