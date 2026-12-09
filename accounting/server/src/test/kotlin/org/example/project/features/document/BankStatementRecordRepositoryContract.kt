package org.example.project.features.document

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.bank.data.repository.BankAccountRepositoryImpl
import org.example.project.features.bank.domain.models.NewBankAccount
import org.example.project.features.document.data.repository.BankStatementRecordRepositoryImpl
import org.example.project.features.document.domain.models.BankStatementHeader
import org.example.project.features.document.domain.models.BankStatementRecord
import org.example.project.features.document.domain.models.NewBankStatement
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.document.domain.repository.BankTransactionRow
import org.example.project.features.supplier.AccountingTestRows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [BankStatementRecordRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the accounting schema per test through [newEngine] (on Postgres including the two self
 * foreign keys). Every call runs inside the engine's own write transaction, as the services run it;
 * `created_at`/`updated_at` come from the mutable [now].
 */
abstract class BankStatementRecordRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: BankStatementRecordRepository
    private var now = LocalDateTime.parse("2026-07-01T08:00:00")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = BankStatementRecordRepositoryImpl(engine) { now }
        write { AccountingTestRows.shop(engine) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(text: String) = LocalDateTime.parse(text)

    private fun document(): Long = write { AccountingTestRows.document(engine, fileType = "BANK_STATEMENT") }

    private fun account(iban: String): Long =
        write { BankAccountRepositoryImpl(engine) { now }.create(NewBankAccount(1L, iban, null, null, null, null, "EUR")).id }

    private fun fullHeader() =
        BankStatementHeader(
            format = "camt053",
            accountIban = "DE89370400440532013000",
            accountBic = "COBADEFFXXX",
            bankName = "Commerzbank",
            accountNumber = "0532013000",
            statementNumber = "7",
            legalSequenceNumber = "2026/7",
            statementDate = at("2026-03-31T00:00:00"),
            periodStart = at("2026-03-01T00:00:00"),
            periodEnd = at("2026-03-31T00:00:00"),
            openingBalance = BigDecimal("1000.5000"),
            closingBalance = BigDecimal("1200.2500"),
            currency = "USD",
        )

    private fun header(
        iban: String? = null,
        accountNumber: String? = null,
        periodStart: LocalDateTime? = null,
        statementDate: LocalDateTime? = null,
    ) = BankStatementHeader(
        format = "manual",
        accountIban = iban,
        accountBic = null,
        bankName = null,
        accountNumber = accountNumber,
        statementNumber = null,
        legalSequenceNumber = null,
        statementDate = statementDate,
        periodStart = periodStart,
        periodEnd = null,
        openingBalance = null,
        closingBalance = null,
        currency = "EUR",
    )

    private fun statement(
        header: BankStatementHeader = header(),
        sourceDocumentId: Long? = null,
    ): BankStatementRecord = write { repository.create(NewBankStatement(sourceDocumentId, header)) }

    private fun row(
        amount: String = "10.00",
        bookingDate: String = "2026-03-02T00:00:00",
        valueDate: String = bookingDate,
        reversal: Boolean = false,
    ) = BankTransactionRow(
        bookingDate = at(bookingDate),
        valueDate = at(valueDate),
        amount = BigDecimal(amount),
        creditDebit = "CREDIT",
        reversalIndicator = reversal,
    )

    private fun entries(
        statementId: Long,
        vararg rows: BankTransactionRow,
    ): List<Long> =
        write {
            repository.replaceTransactions(statementId, rows.toList())
            repository.transactionsOf(statementId).map { it.id }
        }

    private fun allEntryIds(): List<Long> =
        write {
            val ids = mutableListOf<Long>()
            engine.driver.executeQuery(
                null,
                "SELECT id FROM bank_statement_transaction ORDER BY id",
                { cursor ->
                    while (cursor.next().value) ids += checkNotNull(cursor.getLong(0))
                    app.cash.sqldelight.db.QueryResult.Unit
                },
                0,
            )
            ids
        }

    // ---- create / updateHeader ----

    @Test
    fun `create stores every header field and returns the stored row`() {
        val documentId = document()

        val stored = statement(fullHeader(), documentId)

        assertEquals(documentId, stored.sourceDocumentId)
        assertNull(stored.bankAccountId)
        assertEquals("camt053", stored.format)
        assertEquals("DE89370400440532013000", stored.accountIban)
        assertEquals("COBADEFFXXX", stored.accountBic)
        assertEquals("Commerzbank", stored.bankName)
        assertEquals("0532013000", stored.accountNumber)
        assertEquals("7", stored.statementNumber)
        assertEquals("2026/7", stored.legalSequenceNumber)
        assertEquals(at("2026-03-31T00:00:00"), stored.statementDate)
        assertEquals(at("2026-03-01T00:00:00"), stored.periodStart)
        assertEquals(at("2026-03-31T00:00:00"), stored.periodEnd)
        assertEquals(BigDecimal("1000.5000"), stored.openingBalance)
        assertEquals(BigDecimal("1200.2500"), stored.closingBalance)
        assertEquals("USD", stored.currency)
        assertNull(stored.overlappingStatementId)
        assertEquals(now, stored.createdAt)
        assertNull(stored.updatedAt)
        assertEquals(stored, write { repository.findById(stored.id) })
    }

    @Test
    fun `create on an unknown source document is refused by the foreign key`() {
        assertFails { statement(sourceDocumentId = 999_999L) }
        assertTrue(write { repository.unassigned() }.isEmpty())
    }

    @Test
    fun `updateHeader replaces all 13 fields, nulls included, and stamps nothing`() {
        val created = statement(fullHeader())
        now = at("2026-07-02T09:00:00")

        write { repository.updateHeader(created.id, header().copy(format = "mt940", currency = "CHF")) }

        val updated = assertNotNull(write { repository.findById(created.id) })
        assertEquals(
            created.copy(
                format = "mt940",
                accountIban = null,
                accountBic = null,
                bankName = null,
                accountNumber = null,
                statementNumber = null,
                legalSequenceNumber = null,
                statementDate = null,
                periodStart = null,
                periodEnd = null,
                openingBalance = null,
                closingBalance = null,
                currency = "CHF",
            ),
            updated,
        )
        assertNull(updated.updatedAt)
    }

    // ---- replaceTransactions ----

    @Test
    fun `replaceTransactions stamps updated_at and replaces rather than appends`() {
        val s = statement()
        entries(s.id, row("1.00"), row("2.00"))
        now = at("2026-07-03T10:00:00")

        entries(s.id, row("3.00"))

        val stored = write { repository.transactionsOf(s.id) }
        assertEquals(listOf(BigDecimal("3.0000")), stored.map { it.amount })
        assertEquals(at("2026-07-03T10:00:00"), write { repository.findById(s.id) }?.updatedAt)
    }

    @Test
    fun `replaceTransactions stores every row field and rounds money HALF_UP to scale 4`() {
        val s = statement()
        val full =
            BankTransactionRow(
                bookingDate = at("2026-03-02T00:00:00"),
                valueDate = at("2026-03-03T00:00:00"),
                amount = BigDecimal("12.345678"),
                currency = "USD",
                creditDebit = "DEBIT",
                status = "BOOK",
                bankTxDomain = "PMNT",
                bankTxFamily = "RDDT",
                bankTxSubFamily = "ESDD",
                accountServicerReference = "ASR-1",
                endToEndId = "E2E-1",
                mandateId = "MND-1",
                creditorId = "DE98ZZZ09999999999",
                counterpartyName = "Stadtwerke",
                counterpartyIban = "DE02120300000000202051",
                counterpartyBic = "BYLADEM1001",
                remittanceUnstructured = "Abschlag März",
                remittanceStructuredRef = "RF18539007547034",
                reversalIndicator = true,
                rawEntry = "<Ntry/>",
            )

        entries(s.id, full, row("0.00005"))

        val (first, second) = write { repository.transactionsOf(s.id) }
        assertEquals(s.id, first.statementId)
        assertEquals(full.bookingDate, first.bookingDate)
        assertEquals(full.valueDate, first.valueDate)
        assertEquals(BigDecimal("12.3457"), first.amount)
        assertEquals("USD", first.currency)
        assertEquals("DEBIT", first.creditDebit)
        assertEquals("BOOK", first.status)
        assertEquals("PMNT", first.bankTxDomain)
        assertEquals("RDDT", first.bankTxFamily)
        assertEquals("ESDD", first.bankTxSubFamily)
        assertEquals("ASR-1", first.accountServicerReference)
        assertEquals("E2E-1", first.endToEndId)
        assertEquals("MND-1", first.mandateId)
        assertEquals("DE98ZZZ09999999999", first.creditorId)
        assertEquals("Stadtwerke", first.counterpartyName)
        assertEquals("DE02120300000000202051", first.counterpartyIban)
        assertEquals("BYLADEM1001", first.counterpartyBic)
        assertEquals("Abschlag März", first.remittanceUnstructured)
        assertEquals("RF18539007547034", first.remittanceStructuredRef)
        assertTrue(first.reversalIndicator)
        assertEquals("<Ntry/>", first.rawEntry)
        assertNull(first.reversalProcessedAt)
        assertNull(first.openAmount)
        assertNull(first.duplicateOfTransactionId)
        assertEquals(BigDecimal("0.0001"), second.amount)
        assertFalse(second.reversalIndicator)
        assertEquals("EUR", second.currency)
    }

    @Test
    fun `replaceTransactions on an unknown statement throws and deletes nothing`() {
        val s = statement()
        val before = entries(s.id, row("1.00"), row("2.00"))

        val failure = assertFailsWith<NoSuchElementException> { write { repository.replaceTransactions(999_999L, listOf(row())) } }

        assertEquals("Bank statement not found: 999999", failure.message)
        assertEquals(before, allEntryIds())
    }

    @Test
    fun `replaceTransactions clears another statement's duplicate pointers to the replaced entries`() {
        val original = statement()
        val (originalEntry) = entries(original.id, row("5.00"))
        val repeat = statement()
        val (repeatEntry) = entries(repeat.id, row("5.00"))
        write { repository.markDuplicate(repeatEntry, originalEntry) }

        entries(original.id, row("5.00"))

        assertNull(write { repository.transactionsOf(repeat.id) }.single().duplicateOfTransactionId)
    }

    /** Pinned as today's hazard: the CASCADE deletes the allocations and nothing recomputes the targets. */
    @Test
    fun `replaceTransactions deletes the allocations of the replaced entries`() {
        val s = statement()
        val (entry) = entries(s.id, row("5.00"))
        val invoiceId = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "5.00") }
        write { AccountingTestRows.allocation(engine, invoiceId, "5.00", now, bankTransactionId = entry) }
        assertEquals(1, write { repository.allocationsOn(listOf(entry)) }.size)

        entries(s.id, row("5.00"))

        assertTrue(write { repository.allocationsOn(listOf(entry)) }.isEmpty())
    }

    @Test
    fun `transactionsOf groups the entries per statement in id order and leaves a statement without entries absent`() {
        val a = statement()
        val b = statement()
        val empty = statement()
        val idsA = entries(a.id, row("1.00"), row("2.00"))
        val idsB = entries(b.id, row("3.00"))
        val ids = (1_000_000L..1_000_600L).toList() + listOf(b.id, empty.id, a.id)

        val byStatement = write { repository.transactionsOf(ids) }

        assertEquals(mapOf(a.id to idsA, b.id to idsB), byStatement.mapValues { (_, list) -> list.map { it.id } })
        assertEquals(write { repository.transactionsOf(a.id) }, byStatement.getValue(a.id))
    }

    // ---- by source document ----

    @Test
    fun `firstBySourceDocument picks the earliest statement of the document and none when absent`() {
        val documentId = document()
        val first = statement(sourceDocumentId = documentId)
        statement(sourceDocumentId = documentId)

        assertEquals(first, write { repository.firstBySourceDocument(documentId) })
        val withoutStatement = document()
        assertNull(write { repository.firstBySourceDocument(withoutStatement) })
    }

    @Test
    fun `firstBySourceDocuments keeps the earliest per document over more than 500 ids`() {
        val a = document()
        val b = document()
        val withoutStatement = document()
        val firstA = statement(sourceDocumentId = a)
        val firstB = statement(sourceDocumentId = b)
        statement(sourceDocumentId = a)
        statement(sourceDocumentId = b)
        val ids = (1_000_000L..1_000_600L).toList() + listOf(a, withoutStatement, b)

        val byDocument = write { repository.firstBySourceDocuments(ids) }

        assertEquals(mapOf(a to firstA, b to firstB), byDocument)
        assertTrue(write { repository.firstBySourceDocuments(emptyList()) }.isEmpty())
    }

    // ---- account matching ----

    @Test
    fun `otherStatementsOfAccount matches IBAN, else account number, else nothing, excluding itself in id order`() {
        val iban = "DE89370400440532013000"
        val byIban1 = statement(header(iban = iban, accountNumber = "1"))
        statement(header(iban = "DE02120300000000202051", accountNumber = "1"))
        val byIban2 = statement(header(iban = iban))
        val byNumber1 = statement(header(accountNumber = "0532013000"))
        val byNumber2 = statement(header(accountNumber = "0532013000"))

        assertEquals(listOf(byIban1, byIban2), write { repository.otherStatementsOfAccount(iban, "0532013000", excludeId = -1) })
        assertEquals(listOf(byIban2), write { repository.otherStatementsOfAccount(iban, null, excludeId = byIban1.id) })
        assertEquals(listOf(byNumber1), write { repository.otherStatementsOfAccount(null, "0532013000", excludeId = byNumber2.id) })
        assertTrue(write { repository.otherStatementsOfAccount(null, null, excludeId = -1) }.isEmpty())
    }

    @Test
    fun `entryDateRanges gives min and max per statement, a statement without entries is absent`() {
        val s = statement()
        entries(
            s.id,
            row(bookingDate = "2026-01-10T00:00:00"),
            row(bookingDate = "2026-01-09T00:00:00"),
            row(bookingDate = "2026-02-01T00:00:00"),
            row(bookingDate = "2026-01-31T00:00:00"),
        )
        val empty = statement()

        val ranges = write { repository.entryDateRanges(listOf(s.id, empty.id)) }

        assertEquals(mapOf(s.id to (at("2026-01-09T00:00:00") to at("2026-02-01T00:00:00"))), ranges)
        assertTrue(write { repository.entryDateRanges(emptyList()) }.isEmpty())
    }

    @Test
    fun `markOverlap and markDuplicate set and clear their pointers`() {
        val a = statement()
        val b = statement()
        val (entryA) = entries(a.id, row())
        val (entryB) = entries(b.id, row())

        write {
            repository.markOverlap(b.id, a.id)
            repository.markDuplicate(entryB, entryA)
        }
        assertEquals(a.id, write { repository.findById(b.id) }?.overlappingStatementId)
        assertEquals(entryA, write { repository.transactionsOf(b.id) }.single().duplicateOfTransactionId)

        write {
            repository.markOverlap(b.id, null)
            repository.markDuplicate(entryB, null)
        }
        assertNull(write { repository.findById(b.id) }?.overlappingStatementId)
        assertNull(write { repository.transactionsOf(b.id) }.single().duplicateOfTransactionId)
    }

    // ---- accounts ----

    @Test
    fun `unassigned lists the statements without an account in id order`() {
        val accountId = account("DE89370400440532013000")
        val first = statement()
        val assigned = statement()
        val third = statement()
        write { repository.assign(assigned.id, accountId) }

        assertEquals(listOf(first.id, third.id), write { repository.unassigned() }.map { it.id })
    }

    @Test
    fun `assignIfUnassigned never overwrites, assign does`() {
        val accountA = account("DE89370400440532013000")
        val accountB = account("DE02120300000000202051")
        val s = statement()

        assertTrue(write { repository.assignIfUnassigned(s.id, accountA) })
        assertFalse(write { repository.assignIfUnassigned(s.id, accountB) })
        assertEquals(accountA, write { repository.findById(s.id) }?.bankAccountId)
        assertNull(write { repository.findById(s.id) }?.updatedAt)

        assertTrue(write { repository.assign(s.id, accountB) })
        assertEquals(accountB, write { repository.findById(s.id) }?.bankAccountId)
        assertFalse(write { repository.assign(999_999L, accountB) })
        assertFalse(write { repository.assignIfUnassigned(999_999L, accountB) })
    }

    @Test
    fun `the resolver leaves a statement assigned after its read alone`() {
        val resolved = account("DE89370400440532013000")
        val manual = account("DE02120300000000202051")
        val s = statement()

        // The sweep reads the statement as unassigned; a manual assignment commits before its write.
        assertEquals(listOf(s.id), write { repository.unassigned() }.map { it.id })
        write { repository.assign(s.id, manual) }

        assertFalse(write { repository.assignIfUnassigned(s.id, resolved) })
        assertEquals(manual, write { repository.findById(s.id) }?.bankAccountId)
    }

    @Test
    fun `statementsOfAccounts groups per account in period order with missing values first`() {
        val accountA = account("DE89370400440532013000")
        val accountB = account("DE02120300000000202051")
        val s1 = statement(header(periodStart = at("2026-02-01T00:00:00"), statementDate = at("2026-02-28T00:00:00")))
        val s2 = statement(header(statementDate = at("2026-01-31T00:00:00")))
        val s3 = statement(header())
        val s4 = statement(header(periodStart = at("2026-01-01T00:00:00")))
        val other = statement(header(periodStart = at("2026-01-01T00:00:00")))
        write {
            listOf(s1, s2, s3, s4).forEach { repository.assign(it.id, accountA) }
            repository.assign(other.id, accountB)
        }

        val byAccount = write { repository.statementsOfAccounts(listOf(accountA, accountB, 999_999L)) }

        assertEquals(setOf(accountA, accountB), byAccount.keys)
        assertEquals(listOf(s3.id, s2.id, s4.id, s1.id), byAccount.getValue(accountA).map { it.id })
        assertEquals(listOf(other.id), byAccount.getValue(accountB).map { it.id })
    }

    @Test
    fun `transactionCounts counts per statement and leaves a statement without entries absent`() {
        val a = statement()
        val b = statement()
        val empty = statement()
        entries(a.id, row(), row(), row())
        entries(b.id, row())

        assertEquals(mapOf(a.id to 3L, b.id to 1L), write { repository.transactionCounts(listOf(a.id, b.id, empty.id)) })
        assertEquals(3L, write { repository.countTransactions(a.id) })
        assertEquals(0L, write { repository.countTransactions(empty.id) })
    }

    @Test
    fun `transactionPage pages in value date then id order, stable over equal value dates`() {
        val s = statement()
        val ids =
            entries(
                s.id,
                row(valueDate = "2026-03-05T00:00:00", bookingDate = "2026-03-01T00:00:00"),
                row(valueDate = "2026-03-02T00:00:00", bookingDate = "2026-03-01T00:00:00"),
                row(valueDate = "2026-03-02T00:00:00", bookingDate = "2026-03-01T00:00:00"),
                row(valueDate = "2026-03-02T00:00:00", bookingDate = "2026-03-01T00:00:00"),
            )

        val page1 = write { repository.transactionPage(s.id, limit = 2, offset = 0) }.map { it.id }
        val page2 = write { repository.transactionPage(s.id, limit = 2, offset = 2) }.map { it.id }

        assertEquals(listOf(ids[1], ids[2]), page1)
        assertEquals(listOf(ids[3], ids[0]), page2)
        assertEquals(ids.toSet(), (page1 + page2).toSet())
        assertEquals(4, (page1 + page2).size)
    }

    // ---- matching and the reversal sweep ----

    @Test
    fun `transactionOnAccount carries the statement's account and is null for an unknown id`() {
        val accountId = account("DE89370400440532013000")
        val assigned = statement()
        val unassigned = statement()
        val (assignedEntry) = entries(assigned.id, row("7.00"))
        val (unassignedEntry) = entries(unassigned.id, row())
        write { repository.assign(assigned.id, accountId) }

        val onAccount = assertNotNull(write { repository.transactionOnAccount(assignedEntry) })
        assertEquals(accountId, onAccount.bankAccountId)
        assertEquals(write { repository.transactionsOf(assigned.id) }.single(), onAccount.transaction)
        assertNull(write { repository.transactionOnAccount(unassignedEntry) }?.bankAccountId)
        assertNotNull(write { repository.transactionOnAccount(unassignedEntry) })
        assertNull(write { repository.transactionOnAccount(999_999L) })
    }

    @Test
    fun `unsweptReversals excludes stamped and non-reversal entries, in id order`() {
        val accountId = account("DE89370400440532013000")
        val s = statement()
        val (reversal1, stamped, plain, reversal2) =
            entries(s.id, row(reversal = true), row(reversal = true), row(), row(reversal = true))
        write {
            repository.assign(s.id, accountId)
            repository.markReversalsProcessed(listOf(stamped), now)
        }

        val unswept = write { repository.unsweptReversals() }

        assertEquals(listOf(reversal1, reversal2), unswept.map { it.transaction.id })
        assertTrue(unswept.all { it.bankAccountId == accountId })
        assertEquals(now, write { repository.transactionsOf(s.id) }.single { it.id == stamped }.reversalProcessedAt)
        assertNull(write { repository.transactionsOf(s.id) }.single { it.id == plain }.reversalProcessedAt)
    }

    @Test
    fun `nonReversalsBetween is inclusive at both bounds, in id order`() {
        val s = statement()
        val ids =
            entries(
                s.id,
                row(valueDate = "2026-02-28T23:59:59"),
                row(valueDate = "2026-03-01T00:00:00"),
                row(valueDate = "2026-03-10T00:00:00", reversal = true),
                row(valueDate = "2026-03-10T00:00:00"),
                row(valueDate = "2026-03-20T23:59:00"),
                row(valueDate = "2026-03-21T00:00:00"),
            )

        val window = write { repository.nonReversalsBetween(at("2026-03-01T00:00:00"), at("2026-03-20T23:59:00")) }

        // 0 = a second before the window, 2 = a reversal inside it, 5 = the minute after it.
        assertEquals(listOf(ids[1], ids[3], ids[4]), window.map { it.transaction.id })
        assertTrue(window.all { it.bankAccountId == null })
    }

    @Test
    fun `markReversalsProcessed stamps more than 500 entries`() {
        val s = statement()
        val ids = entries(s.id, *Array(501) { row(reversal = true) })

        write { repository.markReversalsProcessed(ids, now) }

        assertTrue(write { repository.unsweptReversals() }.isEmpty())
        assertTrue(write { repository.transactionsOf(s.id) }.all { it.reversalProcessedAt == now })
    }

    @Test
    fun `allocationsOn returns allocation id order with each target id`() {
        val s = statement()
        val (entry1, entry2, untouched) = entries(s.id, row("10.00"), row("20.00"), row("30.00"))
        val invoiceId = write { AccountingTestRows.invoice(engine, supplierId = null, grossTotal = "30.00") }
        val salesInvoiceId = write { AccountingTestRows.salesInvoice(engine, grossTotal = "20.00") }
        val first =
            write {
                AccountingTestRows.allocation(
                    engine,
                    invoiceId = null,
                    amount = "4.125",
                    createdAt = now,
                    targetKind = "SALES_INVOICE",
                    bankTransactionId = entry2,
                    salesInvoiceId = salesInvoiceId,
                )
            }
        val second = write { AccountingTestRows.allocation(engine, invoiceId, "10.00", now, bankTransactionId = entry1) }
        val third = write { AccountingTestRows.allocation(engine, invoiceId, "5.00", now, bankTransactionId = entry2) }

        val allocations = write { repository.allocationsOn(listOf(entry1, entry2, untouched)) }

        assertEquals(listOf(first, second, third), allocations.map { it.id })
        assertEquals(listOf(entry2, entry1, entry2), allocations.map { it.bankTransactionId })
        assertEquals(listOf("SALES_INVOICE", "INVOICE", "INVOICE"), allocations.map { it.targetKind })
        assertEquals(listOf(null, invoiceId, invoiceId), allocations.map { it.invoiceId })
        assertEquals(listOf(salesInvoiceId, null, null), allocations.map { it.salesInvoiceId })
        assertTrue(allocations.all { it.contractInstalmentId == null })
        assertEquals(listOf(BigDecimal("4.1250"), BigDecimal("10.0000"), BigDecimal("5.0000")), allocations.map { it.amount })
        assertTrue(write { repository.allocationsOn(emptyList()) }.isEmpty())
    }
}
