package org.example.project.features.matching

import app.cash.sqldelight.db.SqlDriver
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.document.data.repository.BankStatementRecordRepositoryImpl
import org.example.project.features.matching.data.repository.MatchCandidateRepositoryImpl
import org.example.project.features.matching.data.service.MatchFactsGatherer
import org.example.project.testutils.CountingSqlDriver
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [MatchFactsGatherer.gather] issues a fixed number of statements whatever the candidate counts: the debtor
 * names used to cost one query per distinct debtor.
 *
 * The same transaction is gathered against 1 and then 40 supplier invoices (of distinct suppliers) and 1 and
 * then 40 sales invoices (of distinct debtors), so every batched read is non-empty on both runs. The
 * transaction carries a counterparty IBAN and a creditor id, so both supplier lookups run too.
 *
 * Statements are counted by a [CountingSqlDriver] under the candidate and statement repositories, on TestDb
 * (step 5 S4p). On H2 an Exposed interceptor counted a second side and pinned that the gatherer ran no Exposed
 * statement; on the engine there is no Exposed, so that side is gone and the shared queries are all there is to count.
 */
@Tag("testdb")
@DisplayName("MatchFactsGatherer — fixed query count per transaction")
class MatchFactsGathererQueryCountTest : AccountingScopeTest() {
    private val counting by lazy { CountingSqlDriver(db.engine.driver) }
    private val gatherer by lazy {
        val counted =
            object : DatabaseEngine by db.engine {
                override val driver: SqlDriver = counting
            }
        MatchFactsGatherer(MatchCandidateRepositoryImpl(counted), BankStatementRecordRepositoryImpl(counted, ::currentTimeStamp))
    }

    private var seeded = 0

    @Test
    fun `one candidate and forty candidates cost the same number of statements`() {
        val transactionId = debitTransaction()
        seed(count = 1)
        val single = statementsFor(transactionId, expectedCandidates = 1)
        seed(count = 39)
        val forty = statementsFor(transactionId, expectedCandidates = 40)

        assertTrue(single.any { "debtor" in it }, "the debtor names are a read:\n$single")
        assertTrue(single.any { "normalized_name" in it }, "the supplier names are a read:\n$single")
        assertTrue(single.any { "sepa_creditor_id" in it }, "the creditor lookup ran:\n$single")
        assertTrue(single.any { "supplier_bank_account" in it }, "the IBAN lookup ran:\n$single")
        assertEquals(single.size, forty.size, "statements for 1 candidate:\n$single\nfor 40:\n$forty")
        assertEquals(GATHER_STATEMENTS, single.size, "one statement per read, eight reads:\n$single")
        assertEquals(GATHER_STATEMENTS, forty.size, "one statement per read, eight reads:\n$forty")
    }

    /** The SQL [MatchFactsGatherer.gather] ran for [transactionId]. */
    private fun statementsFor(
        transactionId: Long,
        expectedCandidates: Int,
    ): List<String> {
        counting.clear()
        val facts = gatherer.gather(transactionId, bookedFrom = null)!!
        assertEquals(expectedCandidates, facts.invoiceCandidates.size)
        assertEquals(expectedCandidates, facts.salesInvoiceCandidates.size)
        assertEquals(expectedCandidates, facts.supplierNormalizedNames.size)
        assertEquals(expectedCandidates, facts.debtorNormalizedNames.size)
        return counting.captured.toList()
    }

    private fun partner(name: String): Long =
        fx.partners
            .insert {
                shopId = seededShopId
                this.name = name
                normalizedName = name.lowercase()
                createdAt = AT
            }.id

    /** [count] more supplier invoices and sales invoices, each of its own supplier or debtor. */
    private fun seed(count: Int) {
        repeat(count) {
            val n = ++seeded
            val supplier = fx.suppliers.insert { partnerId = partner("Lieferant $n") }.id
            fx.invoices.insert {
                invoiceNumber = "RE-$n"
                supplierId = supplier
                openAmount = BigDecimal("10.0000")
                issueDate = AT
                createdAt = AT
            }
            val debtor =
                fx.debtors
                    .insert {
                        shopId = seededShopId
                        partnerId = partner("Kunde $n")
                        createdAt = AT
                    }.id
            fx.salesInvoices.insert {
                shopId = seededShopId
                invoiceNumber = "AR-$n"
                status = SalesInvoiceStatus.ISSUED
                revenueOrigin = RevenueOrigin.STANDALONE
                debtorId = debtor
                buyerName = "Kunde $n"
                issueDate = AT
                serviceDate = AT
                openAmount = BigDecimal("10.0000")
                createdAt = AT
            }
        }
    }

    /** One DEBIT entry with a counterparty IBAN and a creditor id, on a statement resolved to an account. */
    private fun debitTransaction(): Long {
        val account =
            fx.bankAccounts.insert {
                shopId = seededShopId
                iban = "DE89370400440532013000"
                createdAt = AT
            }
        val statement =
            fx.statements.insert {
                bankAccountId = account.id
                accountIban = "DE89370400440532013000"
                createdAt = AT
            }
        return fx.transactions
            .insert {
                statementId = statement.id
                bookingDate = AT
                valueDate = AT
                amount = BigDecimal("10.0000")
                creditDebit = "DEBIT"
                counterpartyIban = "DE02120300000000202051"
                creditorId = "DE98ZZZ09999999999"
            }.id
    }

    private companion object {
        val AT = LocalDateTime(2026, 3, 1, 10, 0)

        /** The eight reads of the gatherer's KDoc, each one statement at these sizes. */
        const val GATHER_STATEMENTS = 8
    }
}
