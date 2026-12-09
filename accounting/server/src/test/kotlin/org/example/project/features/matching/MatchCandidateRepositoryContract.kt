package org.example.project.features.matching

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.matching.data.repository.MatchCandidateRepositoryImpl
import org.example.project.features.matching.domain.repository.MatchCandidateRepository
import org.example.project.features.supplier.AccountingTestRows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Behaviour [MatchCandidateRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database
 * with the accounting schema per test through [newEngine]. Rows are written through [AccountingTestRows]; every
 * call runs inside the engine's own write transaction.
 *
 * The residual patterns are the ones `MatchCandidateQueueParityTest` pins against the allocation queue: a
 * negative `open_amount` must stop the cascade (the `+ 0.0` comparison is numeric on SQLite TEXT, where a
 * string comparison would read `'-5.0000' > 0` as true).
 */
abstract class MatchCandidateRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: MatchCandidateRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = MatchCandidateRepositoryImpl(engine)
        write { AccountingTestRows.shop(engine) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(text: String) = LocalDateTime.parse(text)

    /** open × due × gross, each positive / zero / negative / NULL, and whether the cascade leaves it open. */
    private val cascade: List<Pair<Triple<String?, String?, String?>, Boolean>> =
        listOf(
            Triple("50", "0", "0") to true,
            Triple("0", "40", "30") to false,
            Triple("-5", "40", "30") to false,
            Triple("0.0001", null, null) to true,
            Triple(null, "40", "0") to true,
            Triple(null, "0", "30") to false,
            Triple(null, "-1", "30") to false,
            Triple(null, null, "30") to true,
            Triple(null, null, "0") to false,
            Triple(null, null, "-30") to false,
            Triple(null, null, null) to false,
        )

    @Test
    fun `openInvoices follows the residual cascade on every NULL, zero and negative pattern`() {
        val expected =
            write {
                cascade.mapNotNull { (amounts, open) ->
                    val id = AccountingTestRows.invoice(engine, null, amounts.first, amounts.second, amounts.third)
                    id.takeIf { open }
                }
            }

        val rows = write { repository.openInvoices(bookedFrom = null, limit = 500) }

        assertEquals(expected, rows.map { it.id })
    }

    @Test
    fun `openInvoices carries the stored columns`() {
        val supplier = write { AccountingTestRows.supplierWithParty(engine, "Metro AG") }
        val id =
            write {
                AccountingTestRows.invoice(
                    engine,
                    supplier,
                    openAmount = null,
                    amountDue = "40.5",
                    grossTotal = "41",
                    invoiceNumber = "RE-1",
                    issueDate = at("2026-02-01T00:00:00"),
                    dueDate = at("2026-03-01T00:00:00"),
                    paymentReference = "VZ-1",
                )
            }

        val row = write { repository.openInvoices(null, 500) }.single()

        assertEquals(id, row.id)
        assertEquals("RE-1", row.invoiceNumber)
        assertEquals("VZ-1", row.paymentReference)
        assertEquals(supplier, row.supplierId)
        assertEquals(at("2026-02-01T00:00:00"), row.issueDate)
        assertEquals(at("2026-03-01T00:00:00"), row.dueDate)
        assertNull(row.openAmount)
        assertEquals(BigDecimal("40.5000"), row.amountDue)
        assertEquals(BigDecimal("41.0000"), row.taxInclusiveTotal)
    }

    @Test
    fun `openInvoices drops a paid booking and keeps an unpaid one`() {
        val (paid, unpaid, none) =
            write {
                val paid = AccountingTestRows.invoice(engine, null, openAmount = "10")
                AccountingTestRows.booking(engine, paid, paidAt = at("2026-03-01T00:00:00"))
                val unpaid = AccountingTestRows.invoice(engine, null, openAmount = "10")
                AccountingTestRows.booking(engine, unpaid, paidAt = null)
                Triple(paid, unpaid, AccountingTestRows.invoice(engine, null, openAmount = "10"))
            }

        val ids = write { repository.openInvoices(null, 500) }.map { it.id }

        assertEquals(listOf(unpaid, none), ids, "paid invoice $paid must be absent")
    }

    @Test
    fun `openInvoices keeps an undated invoice under a cut-off and is inclusive at the cut-off`() {
        val ids =
            write {
                listOf(null, at("2026-01-31T23:59:59"), at("2026-02-01T00:00:00"), at("2026-02-01T10:00:00"))
                    .map { AccountingTestRows.invoice(engine, null, openAmount = "10", issueDate = it) }
            }

        val within = write { repository.openInvoices(at("2026-02-01T00:00:00"), 500) }.map { it.id }

        assertEquals(listOf(ids[0], ids[2], ids[3]), within)
        assertEquals(ids, write { repository.openInvoices(null, 500) }.map { it.id })
    }

    @Test
    fun `openInvoices orders undated due dates last, equal due dates by id, and applies the limit`() {
        val ids =
            write {
                listOf(null, at("2026-05-01T00:00:00"), at("2026-04-01T00:00:00"), null, at("2026-04-01T00:00:00"))
                    .map { AccountingTestRows.invoice(engine, null, openAmount = "10", dueDate = it) }
            }

        val ordered = write { repository.openInvoices(null, 500) }.map { it.id }

        assertEquals(listOf(ids[2], ids[4], ids[1], ids[0], ids[3]), ordered)
        assertEquals(ordered.take(3), write { repository.openInvoices(null, 3) }.map { it.id })
    }

    @Test
    fun `openSalesInvoices returns only ISSUED rows, follows the cascade and orders by issue date then id`() {
        val expected =
            write {
                listOf("DRAFT", "CANCELLED", "POS_SETTLED").forEach { status ->
                    AccountingTestRows.salesInvoice(engine, status = status, openAmount = "10")
                }
                val open =
                    cascade.mapNotNull { (amounts, open) ->
                        val id =
                            AccountingTestRows.salesInvoice(
                                engine,
                                openAmount = amounts.first,
                                amountDue = amounts.second,
                                grossTotal = amounts.third,
                                issueDate = at("2026-03-01T00:00:00"),
                            )
                        id.takeIf { open }
                    }
                val earlier = AccountingTestRows.salesInvoice(engine, openAmount = "10", issueDate = at("2026-02-01T00:00:00"))
                listOf(earlier) + open
            }

        val rows = write { repository.openSalesInvoices(null, 500) }

        assertEquals(expected, rows.map { it.id })
        assertEquals(expected.take(2), write { repository.openSalesInvoices(null, 2) }.map { it.id })
    }

    @Test
    fun `openSalesInvoices is inclusive at the cut-off and carries the stored columns`() {
        val debtor = write { AccountingTestRows.debtor(engine, AccountingTestRows.party(engine, "Kunde GmbH")) }
        val ids =
            write {
                listOf(
                    AccountingTestRows.salesInvoice(engine, openAmount = "10", issueDate = at("2026-01-31T23:59:59")),
                    AccountingTestRows.salesInvoice(
                        engine,
                        openAmount = null,
                        amountDue = "12.5",
                        grossTotal = "13",
                        issueDate = at("2026-02-01T00:00:00"),
                        dueDate = at("2026-03-01T00:00:00"),
                        debtorId = debtor,
                    ),
                    AccountingTestRows.salesInvoice(engine, openAmount = "10", issueDate = at("2026-02-02T00:00:00")),
                )
            }

        val rows = write { repository.openSalesInvoices(at("2026-02-01T00:00:00"), 500) }

        assertEquals(listOf(ids[1], ids[2]), rows.map { it.id })
        val row = rows.first()
        assertEquals(debtor, row.debtorId)
        assertEquals(at("2026-02-01T00:00:00"), row.issueDate)
        assertEquals(at("2026-03-01T00:00:00"), row.dueDate)
        assertNull(row.openAmount)
        assertEquals(BigDecimal("12.5000"), row.amountDue)
        assertEquals(BigDecimal("13.0000"), row.taxInclusiveTotal)
        assertNull(rows.last().debtorId)
    }

    @Test
    fun `settleableInstalments drops inactive contracts and settled instalments, keeps NULL, newest first`() {
        val expected =
            write {
                val supplier = AccountingTestRows.supplierWithParty(engine, "Vermieter KG")
                val active =
                    AccountingTestRows.contract(
                        engine,
                        name = "Miete",
                        supplierId = supplier,
                        expectedAmount = "100",
                        tolerancePct = "2.5",
                        toleranceAbs = "1",
                        sepaMandateId = "MANDAT-1",
                    )
                val other = AccountingTestRows.contract(engine, name = "Leasing")
                val inactive = AccountingTestRows.contract(engine, name = "Alt", isActive = false)
                AccountingTestRows.instalment(engine, inactive, at("2026-06-01T00:00:00"))
                AccountingTestRows.instalment(engine, active, at("2026-07-01T00:00:00"), openAmount = "0")
                AccountingTestRows.instalment(engine, active, at("2026-08-01T00:00:00"), openAmount = "-1")
                val open = AccountingTestRows.instalment(engine, active, at("2026-01-01T00:00:00"), expectedAmount = "99", openAmount = "0.0001")
                val unset = AccountingTestRows.instalment(engine, active, at("2026-03-01T00:00:00"))
                // Same due date as `unset`, higher id: it sorts first.
                val sameDay = AccountingTestRows.instalment(engine, other, at("2026-03-01T00:00:00"))
                val newest = AccountingTestRows.instalment(engine, other, at("2026-05-01T00:00:00"), openAmount = "5")
                listOf(newest, sameDay, unset, open)
            }

        val rows = write { repository.settleableInstalments(500) }

        assertEquals(expected, rows.map { it.instalmentId })
        assertEquals(expected.take(2), write { repository.settleableInstalments(2) }.map { it.instalmentId })
        val miete = rows.single { it.openAmount != null && it.contractName == "Miete" }
        assertEquals(BigDecimal("99.0000"), miete.expectedAmount)
        assertEquals(BigDecimal("100.0000"), miete.contractExpectedAmount)
        assertEquals(BigDecimal("2.5000"), miete.tolerancePct)
        assertEquals(BigDecimal("1.0000"), miete.toleranceAbs)
        assertEquals("MANDAT-1", miete.sepaMandateId)
        assertEquals(at("2026-01-01T00:00:00"), miete.dueDate)
        assertEquals(BigDecimal("0.0001"), miete.openAmount)
        val leasing = rows.first { it.contractName == "Leasing" }
        assertNull(leasing.supplierId)
        assertNull(leasing.contractExpectedAmount)
    }

    @Test
    fun `supplierIdForIban picks the lowest account id across two parties with one IBAN`() {
        val iban = "DE02120300000000202051"
        val (first, second) =
            write {
                val laterParty = AccountingTestRows.party(engine, "Zweite GmbH")
                val earlierParty = AccountingTestRows.party(engine, "Erste GmbH")
                val laterSupplier = AccountingTestRows.supplierOfParty(engine, laterParty)
                val earlierSupplier = AccountingTestRows.supplierOfParty(engine, earlierParty)
                // The party created first holds the higher account id: the answer follows the account, not the party.
                AccountingTestRows.partyBankAccount(engine, earlierParty, iban)
                AccountingTestRows.partyBankAccount(engine, laterParty, iban)
                earlierSupplier to laterSupplier
            }

        assertEquals(first, write { repository.supplierIdForIban(iban) }, "not $second")
        assertNull(write { repository.supplierIdForIban(" ") })
        assertNull(write { repository.supplierIdForIban(null) })
        assertNull(write { repository.supplierIdForIban("DE00000000000000000000") })
    }

    @Test
    fun `supplierIdForCreditorId picks the lowest supplier id`() {
        val lowest =
            write {
                val low = AccountingTestRows.supplierOfParty(engine, AccountingTestRows.party(engine, "A"), sepaCreditorId = "DE98ZZZ09999999999")
                AccountingTestRows.supplierOfParty(engine, AccountingTestRows.party(engine, "B"), sepaCreditorId = "DE98ZZZ09999999999")
                AccountingTestRows.supplierOfParty(engine, AccountingTestRows.party(engine, "C"), sepaCreditorId = "DE11ZZZ00000000001")
                low
            }

        assertEquals(lowest, write { repository.supplierIdForCreditorId("DE98ZZZ09999999999") })
        assertNull(write { repository.supplierIdForCreditorId("") })
        assertNull(write { repository.supplierIdForCreditorId(null) })
        assertNull(write { repository.supplierIdForCreditorId("DE00ZZZ00000000000") })
    }

    @Test
    fun `supplier and debtor names are batched over more than 500 ids`() {
        val (suppliers, debtors) =
            write {
                val suppliers = (1..501).associate { n -> AccountingTestRows.supplierWithParty(engine, "Lieferant $n") to "lieferant $n" }
                val debtors =
                    (1..501).associate { n ->
                        AccountingTestRows.debtor(engine, AccountingTestRows.party(engine, "Kunde $n")) to "Kunde $n"
                    }
                suppliers to debtors
            }

        assertEquals(suppliers, write { repository.supplierNormalizedNames(suppliers.keys + 999_999L) })
        assertEquals(debtors, write { repository.debtorNames(debtors.keys + 999_999L) })
        assertEquals(emptyMap<Long, String>(), write { repository.debtorNames(emptyList()) })
    }

    @Test
    fun `a debtor whose party name is blank is returned as stored`() {
        val debtor = write { AccountingTestRows.debtor(engine, AccountingTestRows.party(engine, " ")) }

        assertEquals(mapOf(debtor to " "), write { repository.debtorNames(listOf(debtor)) })
    }
}
