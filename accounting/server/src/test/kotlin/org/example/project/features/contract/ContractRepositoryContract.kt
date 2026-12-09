package org.example.project.features.contract

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.db.DatabaseEngine
import org.example.project.features.contract.data.repository.CONTRACT_INSTALMENT_DUE_KEY
import org.example.project.features.contract.data.repository.ContractRepositoryImpl
import org.example.project.features.contract.domain.models.ContractInterval
import org.example.project.features.contract.domain.models.ContractRecord
import org.example.project.features.contract.domain.repository.ContractRepository
import org.example.project.features.contract.domain.repository.ContractValues
import org.example.project.features.supplier.AccountingTestRows
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [ContractRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database
 * with the accounting schema per test through [newEngine]. Every call runs inside the engine's own write
 * transaction, as the services run it.
 */
abstract class ContractRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: ContractRepository
    private var now = LocalDateTime.parse("2026-07-01T08:00:00")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = ContractRepositoryImpl(engine) { now }
        write { AccountingTestRows.shop(engine) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(text: String) = LocalDateTime.parse(text)

    private fun values(
        name: String = "Miete Ladenlokal",
        description: String? = null,
        isActive: Boolean = true,
    ) = ContractValues(
        name = name,
        interval = ContractInterval.MONTHLY,
        dueDay = 1,
        startDate = at("2026-01-01T00:00:00"),
        description = description,
        isActive = isActive,
    )

    private fun contract(
        name: String = "Miete Ladenlokal",
        description: String? = null,
        isActive: Boolean = true,
    ): ContractRecord = write { repository.create(1, values(name, description, isActive)) }

    private fun instalment(
        contractId: Long,
        dueDate: String,
        expected: String? = "850.0000",
    ): Long = write { checkNotNull(repository.createInstalmentIfAbsent(contractId, at(dueDate), expected?.let(::BigDecimal))).id }

    @Test
    fun `create stores every field and returns the stored row`() {
        val (supplierId, documentId) = write { AccountingTestRows.supplierWithParty(engine, "Stadtwerke") to AccountingTestRows.document(engine) }
        val full =
            ContractValues(
                name = "Strom \"Ökotarif\"",
                interval = ContractInterval.WEEKLY,
                dueDay = 15,
                dueWeekday = 3,
                startDate = at("2026-02-01T00:00:00"),
                description = "Lieferung Strom",
                supplierId = supplierId,
                expectedAmount = BigDecimal("120.5000"),
                tolerancePct = BigDecimal("5.0000"),
                toleranceAbs = BigDecimal("10.0000"),
                endDate = at("2027-01-31T00:00:00"),
                noticePeriodDays = 30,
                expectsInvoice = true,
                sepaMandateId = "MNDT-1",
                defaultAccountNo = "4240",
                defaultBuCode = "9",
                defaultCostCenter = "KST1",
                documentId = documentId,
                isActive = true,
            )

        val created = write { repository.create(1, full) }

        val expected =
            ContractRecord(
                id = created.id,
                shopId = 1,
                supplierId = supplierId,
                name = "Strom \"Ökotarif\"",
                description = "Lieferung Strom",
                expectedAmount = BigDecimal("120.5000"),
                tolerancePct = BigDecimal("5.0000"),
                toleranceAbs = BigDecimal("10.0000"),
                interval = "WEEKLY",
                dueDay = 15,
                dueWeekday = 3,
                startDate = at("2026-02-01T00:00:00"),
                endDate = at("2027-01-31T00:00:00"),
                noticePeriodDays = 30,
                expectsInvoice = true,
                sepaMandateId = "MNDT-1",
                defaultAccountNo = "4240",
                defaultBuCode = "9",
                defaultCostCenter = "KST1",
                documentId = documentId,
                isActive = true,
                createdAt = now,
                updatedAt = null,
            )
        assertEquals(expected, created)
        assertEquals(expected, write { repository.findById(created.id) })
    }

    @Test
    fun `update replaces every editable field and stamps updated_at only`() {
        val (supplierId, documentId) = write { AccountingTestRows.supplierWithParty(engine, "Stadtwerke") to AccountingTestRows.document(engine) }
        val created =
            write {
                repository.create(
                    1,
                    values().copy(
                        supplierId = supplierId,
                        documentId = documentId,
                        tolerancePct = BigDecimal("5"),
                        toleranceAbs = BigDecimal("10"),
                        expectedAmount = BigDecimal("850"),
                    ),
                )
            }
        val createdAt = now
        now = at("2026-07-02T09:30:00")

        write {
            repository.update(
                created.id,
                ContractValues(
                    name = "Miete Lager",
                    interval = ContractInterval.QUARTERLY,
                    dueDay = 31,
                    startDate = at("2026-04-01T00:00:00"),
                    description = "neu",
                    expectedAmount = BigDecimal("1400"),
                    endDate = at("2026-12-31T00:00:00"),
                    noticePeriodDays = 90,
                    expectsInvoice = true,
                    sepaMandateId = "M-2",
                    defaultAccountNo = "4210",
                    defaultBuCode = "8",
                    defaultCostCenter = "KST2",
                    isActive = false,
                ),
            )
        }

        val stored = assertNotNull(write { repository.findById(created.id) })
        assertEquals("Miete Lager", stored.name)
        assertEquals("QUARTERLY", stored.interval)
        assertEquals(31, stored.dueDay)
        assertNull(stored.dueWeekday)
        assertEquals(at("2026-04-01T00:00:00"), stored.startDate)
        assertEquals("neu", stored.description)
        assertEquals(BigDecimal("1400.0000"), stored.expectedAmount)
        assertEquals(at("2026-12-31T00:00:00"), stored.endDate)
        assertEquals(90, stored.noticePeriodDays)
        assertTrue(stored.expectsInvoice)
        assertEquals("M-2", stored.sepaMandateId)
        assertEquals("4210", stored.defaultAccountNo)
        assertEquals("8", stored.defaultBuCode)
        assertEquals("KST2", stored.defaultCostCenter)
        assertFalse(stored.isActive)
        assertNull(stored.supplierId, "a non-null supplier is cleared")
        assertNull(stored.documentId, "a non-null document is cleared")
        assertNull(stored.tolerancePct)
        assertNull(stored.toleranceAbs)
        assertEquals(1, stored.shopId)
        assertEquals(createdAt, stored.createdAt, "created_at is untouched")
        assertEquals(now, stored.updatedAt)
    }

    @Test
    fun `decimals round half up to scale 4 and read back at scale 4`() {
        val created =
            write {
                repository.create(1, values().copy(tolerancePct = BigDecimal("5.12345"), expectedAmount = BigDecimal("850"), toleranceAbs = null))
            }

        val stored = assertNotNull(write { repository.findById(created.id) })
        assertEquals("5.1235", stored.tolerancePct?.toPlainString())
        assertEquals("850.0000", stored.expectedAmount?.toPlainString())
        assertNull(stored.toleranceAbs)
        assertEquals("850.0000", created.expectedAmount?.toPlainString(), "create returns the stored row")
    }

    @Test
    fun `findById of an unknown id is null`() {
        assertNull(write { repository.findById(999_999) })
    }

    @Test
    fun `list filters, searches name and description, and breaks name ties by id`() {
        val miete = contract("Miete Ladenlokal")
        contract("Miete Lager", isActive = false)
        val kaffee = contract("Vertrag 4711", description = "Kaffeemaschine Wartung")
        val stromA = contract("Strom")
        val stromB = contract("Strom")

        assertEquals(listOf(miete.id, stromA.id, stromB.id, kaffee.id), write { repository.list() }.map { it.id })
        assertEquals(5, write { repository.list(includeInactive = true) }.size)
        assertEquals(listOf("Miete Ladenlokal"), write { repository.list(search = "miete") }.map { it.name })
        assertEquals(listOf("Vertrag 4711"), write { repository.list(search = "KAFFEE") }.map { it.name })
        assertEquals(4, write { repository.list(search = "   ") }.size, "a blank search is not a filter")
        assertEquals(
            listOf("Miete Ladenlokal", "Miete Lager"),
            write { repository.list(includeInactive = true, search = " miete ") }.map { it.name },
        )
    }

    @Test
    fun `activeContracts are in id order and exclude inactive ones`() {
        val b = contract("B")
        contract("A", isActive = false)
        val c = contract("A")

        assertEquals(listOf(b.id, c.id), write { repository.activeContracts() }.map { it.id })
    }

    @Test
    fun `instalmentsFor and instalmentsForContracts order by due date then id and group by contract`() {
        val first = contract("Erster")
        val later = instalment(first.id, "2026-05-01T00:00:00")
        val earlier = instalment(first.id, "2026-03-01T00:00:00")
        val many =
            write {
                (1..LIST_CHUNK_PLUS_ONE).map { n ->
                    val record = repository.create(1, values(name = "Vertrag $n"))
                    checkNotNull(repository.createInstalmentIfAbsent(record.id, at("2026-04-01T00:00:00"), null))
                    record.id
                }
            }

        assertEquals(listOf(earlier, later), write { repository.instalmentsFor(first.id) }.map { it.id })

        val grouped = write { repository.instalmentsForContracts(listOf(first.id) + many) }
        assertEquals(LIST_CHUNK_PLUS_ONE + 1, grouped.size, "every contract past the 500-id chunk is grouped")
        assertEquals(listOf(earlier, later), grouped.getValue(first.id).map { it.id })
        assertTrue(many.all { grouped.getValue(it).size == 1 })
        assertEquals(emptyMap(), write { repository.instalmentsForContracts(emptyList()) })
    }

    @Test
    fun `createInstalmentIfAbsent inserts OPEN once and returns null for the same due date`() {
        val one = contract("Eins")
        val two = contract("Zwei")
        now = at("2026-07-03T06:00:00")

        val created = assertNotNull(write { repository.createInstalmentIfAbsent(one.id, at("2026-08-01T00:00:00"), BigDecimal("99.9")) })
        assertEquals("OPEN", created.status)
        assertNull(created.openAmount)
        assertNull(created.invoiceId)
        assertEquals(now, created.createdAt)
        assertEquals(one.id, created.contractId)
        assertEquals(at("2026-08-01T00:00:00"), created.dueDate)
        assertEquals("99.9000", created.expectedAmount?.toPlainString())

        assertNull(write { repository.createInstalmentIfAbsent(one.id, at("2026-08-01T00:00:00"), BigDecimal("99.9")) })
        assertEquals(1, write { repository.instalmentsFor(one.id) }.size)
        assertNotNull(write { repository.createInstalmentIfAbsent(two.id, at("2026-08-01T00:00:00"), null) }, "another contract, same date")
    }

    @Test
    fun `the unique key refuses a second instalment for one due date`() {
        val one = contract("Eins")
        instalment(one.id, "2026-08-01T00:00:00")
        val queries = AccountingDatabases.create(engine.driver).contractQueries

        val error =
            runCatching {
                write { queries.insertInstalment(one.id, at("2026-08-01T00:00:00"), Decimal.parse("1"), now) }
            }.exceptionOrNull()

        assertNotNull(error, "the second insert is refused")
        assertTrue(engine.errors.violates(error, CONTRACT_INSTALMENT_DUE_KEY), "by the (contract_id, due_date) key: $error")
        assertEquals(1, write { repository.instalmentsFor(one.id) }.size)
    }

    @Test
    fun `invoiceTotalsForInstalments prefers amount due, falls back to the gross, and omits an invoice with neither`() {
        val one = contract("Eins")
        val withDue = instalment(one.id, "2026-03-01T00:00:00")
        val withGross = instalment(one.id, "2026-04-01T00:00:00")
        val withNeither = instalment(one.id, "2026-05-01T00:00:00")
        val unlinked = instalment(one.id, "2026-06-01T00:00:00")
        write {
            AccountingTestRows.linkInstalmentInvoice(engine, withDue, AccountingTestRows.invoice(engine, null, amountDue = "100", grossTotal = "119"))
            AccountingTestRows.linkInstalmentInvoice(engine, withGross, AccountingTestRows.invoice(engine, null, grossTotal = "119"))
            AccountingTestRows.linkInstalmentInvoice(engine, withNeither, AccountingTestRows.invoice(engine, null))
        }

        val totals = write { repository.invoiceTotalsForInstalments(listOf(withDue, withGross, withNeither, unlinked)) }

        assertEquals(mapOf(withDue to BigDecimal("100.0000"), withGross to BigDecimal("119.0000")), totals)
        assertEquals(withDue, write { repository.instalmentsFor(one.id) }.first().id)
        assertNotNull(write { repository.instalmentsFor(one.id) }.first().invoiceId)
    }

    @Test
    fun `invoiceNumbersFor omits a null number`() {
        val (numbered, unnumbered) =
            write { AccountingTestRows.invoice(engine, null, invoiceNumber = "RE-1") to AccountingTestRows.invoice(engine, null) }

        assertEquals(mapOf(numbered to "RE-1"), write { repository.invoiceNumbersFor(listOf(numbered, unnumbered, 999_999)) })
    }

    @Test
    fun `allocatedAmountsForInstalments groups exact amounts by instalment`() {
        val one = contract("Eins")
        val instalmentId = instalment(one.id, "2026-03-01T00:00:00")
        val other = instalment(one.id, "2026-04-01T00:00:00")
        write {
            repeat(3) {
                AccountingTestRows.allocation(
                    engine,
                    invoiceId = null,
                    amount = "33.3333",
                    createdAt = at("2026-03-02T10:00:00"),
                    targetKind = "CONTRACT_INSTALMENT",
                    contractInstalmentId = instalmentId,
                )
            }
            AccountingTestRows.allocation(engine, AccountingTestRows.invoice(engine, null), "50", at("2026-03-02T10:00:00"))
        }

        val allocated = write { repository.allocatedAmountsForInstalments(listOf(instalmentId, other)) }

        assertEquals(setOf(instalmentId), allocated.keys, "an allocation to an invoice is ignored")
        assertEquals(List(3) { BigDecimal("33.3333") }, allocated.getValue(instalmentId))
        assertEquals(BigDecimal("99.9999"), allocated.getValue(instalmentId).reduce(BigDecimal::add))
    }

    @Test
    fun `supplierNamesFor returns the party name and omits unknown ids`() {
        val supplierId = write { AccountingTestRows.supplierWithParty(engine, "Stadtwerke München") }

        assertEquals(mapOf(supplierId to "Stadtwerke München"), write { repository.supplierNamesFor(listOf(supplierId, 999_999)) })
        assertEquals(emptyMap(), write { repository.supplierNamesFor(emptyList()) })
    }

    @Test
    fun documentExists() {
        val documentId = write { AccountingTestRows.document(engine) }

        assertTrue(write { repository.documentExists(documentId) })
        assertFalse(write { repository.documentExists(999_999) })
    }

    private companion object {
        const val LIST_CHUNK_PLUS_ONE = 501
    }
}
