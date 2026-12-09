package org.example.project.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.document.domain.repository.BankTransactionRow
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.bankStatement
import org.example.project.testutils.seed.documents.replaceTransactions
import org.example.project.testutils.seed.documents.transactionsOf
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Repository test for the bank statement side of `BankStatementRecordRepository` (on TestDb since step 5 S4j; the H2
 * version went through `LegacyDocumentFixtures`, whose statement calls are the same repository).
 *
 * The old model kept transactions in a JSON blob whose DTO carried only four fields, so the
 * counterparty data present in the source statement was silently discarded at the DTO boundary.
 * These tests pin that nothing is dropped any more.
 *
 * Both round trips deliberately span two transactions, so the read sees what the database stored rather than what
 * was written.
 */
@Tag("testdb")
class BankStatementRepositoryTest {
    private fun scenario(block: TestDbScope.() -> Unit) =
        testDbApp(setupData = {
            it.seed.shop()
            it.seed.admin()
        }) { _, db -> db.block() }

    @Test
    fun `counterparty and direction survive a round trip`() {
        scenario {
            val statementId =
                run {
                    val stmt =
                        seed.bankStatement(
                            sourceDocumentId = null,
                            format = "camt053",
                            accountIban = "DE02120300000000202051",
                        )
                    seed.replaceTransactions(
                        stmt.id,
                        listOf(
                            BankTransactionRow(
                                bookingDate = LocalDateTime(2026, 3, 12, 0, 0),
                                valueDate = LocalDateTime(2026, 3, 13, 0, 0),
                                amount = BigDecimal("12.5000"),
                                currency = "EUR",
                                creditDebit = "DEBIT",
                                counterpartyName = "Deutsche Post AG",
                                counterpartyIban = "DE99500105175417123456",
                                endToEndId = "E2E-1",
                            ),
                        ),
                    )
                    stmt.id
                }

            run {
                val rows = transactionsOf(statementId)
                assertEquals(1, rows.size)
                assertEquals("Deutsche Post AG", rows[0].counterpartyName)
                assertEquals("DEBIT", rows[0].creditDebit)
                assertEquals("E2E-1", rows[0].endToEndId)
            }
        }
    }

    /**
     * The defect this task exists to prevent is a mapper that drops fields. One populated field
     * would not catch nineteen dropped ones, so this writes every column and reads each back.
     */
    @Test
    fun `every transaction field survives a round trip`() {
        scenario {
            val statementId =
                run {
                    val stmt = seed.bankStatement(sourceDocumentId = null, format = "camt053")
                    seed.replaceTransactions(
                        stmt.id,
                        listOf(
                            BankTransactionRow(
                                bookingDate = LocalDateTime(2026, 3, 12, 8, 30),
                                valueDate = LocalDateTime(2026, 3, 13, 9, 45),
                                amount = BigDecimal("1234.5678"),
                                currency = "CHF",
                                creditDebit = "CREDIT",
                                status = "BOOK",
                                bankTxDomain = "PMNT",
                                bankTxFamily = "RCDT",
                                bankTxSubFamily = "ESCT",
                                accountServicerReference = "ASR-77",
                                endToEndId = "E2E-77",
                                mandateId = "MND-77",
                                creditorId = "DE98ZZZ09999999999",
                                counterpartyName = "Deutsche Post AG",
                                counterpartyIban = "DE99500105175417123456",
                                counterpartyBic = "DEUTDEFFXXX",
                                remittanceUnstructured = "Rechnung RE-2026-0042",
                                remittanceStructuredRef = "RF18539007547034",
                                reversalIndicator = true,
                                rawEntry = "<Ntry>raw</Ntry>",
                            ),
                        ),
                    )
                    stmt.id
                }

            run {
                val rows = transactionsOf(statementId)
                val row = rows.single()
                assertEquals(LocalDateTime(2026, 3, 12, 8, 30), row.bookingDate)
                assertEquals(LocalDateTime(2026, 3, 13, 9, 45), row.valueDate)
                assertEquals(BigDecimal("1234.5678"), row.amount)
                assertEquals("CHF", row.currency)
                assertEquals("CREDIT", row.creditDebit)
                assertEquals("BOOK", row.status)
                assertEquals("PMNT", row.bankTxDomain)
                assertEquals("RCDT", row.bankTxFamily)
                assertEquals("ESCT", row.bankTxSubFamily)
                assertEquals("ASR-77", row.accountServicerReference)
                assertEquals("E2E-77", row.endToEndId)
                assertEquals("MND-77", row.mandateId)
                assertEquals("DE98ZZZ09999999999", row.creditorId)
                assertEquals("Deutsche Post AG", row.counterpartyName)
                assertEquals("DE99500105175417123456", row.counterpartyIban)
                assertEquals("DEUTDEFFXXX", row.counterpartyBic)
                assertEquals("Rechnung RE-2026-0042", row.remittanceUnstructured)
                assertEquals("RF18539007547034", row.remittanceStructuredRef)
                assertTrue(row.reversalIndicator)
                assertEquals("<Ntry>raw</Ntry>", row.rawEntry)
            }
        }
    }

    /**
     * Entries are owned by the statement, so a second write replaces the whole set. A mapper that
     * appended instead would still satisfy the two round-trip tests above, which each call
     * `replaceTransactions` only once.
     */
    @Test
    fun `replaceTransactions replaces rather than appends`() {
        scenario {
            val statementId =
                run {
                    val stmt = seed.bankStatement(sourceDocumentId = null, format = "camt053")
                    seed.replaceTransactions(
                        stmt.id,
                        listOf(
                            transactionRow(endToEndId = "E2E-OLD-1", counterpartyName = "Alte Post AG"),
                            transactionRow(endToEndId = "E2E-OLD-2", counterpartyName = "Alte Bahn AG"),
                        ),
                    )
                    seed.replaceTransactions(
                        stmt.id,
                        listOf(transactionRow(endToEndId = "E2E-NEW", counterpartyName = "Neue Post AG")),
                    )
                    stmt.id
                }

            run {
                val rows = transactionsOf(statementId)
                assertEquals(1, rows.size)
                assertEquals("E2E-NEW", rows[0].endToEndId)
                assertEquals("Neue Post AG", rows[0].counterpartyName)
            }
        }
    }

    private fun transactionRow(
        endToEndId: String,
        counterpartyName: String,
    ) = BankTransactionRow(
        bookingDate = LocalDateTime(2026, 3, 12, 0, 0),
        valueDate = LocalDateTime(2026, 3, 13, 0, 0),
        amount = BigDecimal("12.5000"),
        creditDebit = "DEBIT",
        endToEndId = endToEndId,
        counterpartyName = counterpartyName,
    )
}
