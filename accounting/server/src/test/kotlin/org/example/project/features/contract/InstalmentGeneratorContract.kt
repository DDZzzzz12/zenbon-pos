package org.example.project.features.contract

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.contract.data.repository.ContractRepositoryImpl
import org.example.project.features.contract.data.service.InstalmentGenerator
import org.example.project.features.contract.domain.models.ContractInterval
import org.example.project.features.contract.domain.repository.ContractRepository
import org.example.project.features.contract.domain.repository.ContractValues
import org.example.project.features.supplier.AccountingTestRows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The real [InstalmentGenerator] over the real [ContractRepositoryImpl] on every engine. The generator owns
 * its write transaction, so each run is called bare; subclasses supply a fresh, empty accounting database.
 */
abstract class InstalmentGeneratorContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: ContractRepository
    private lateinit var generator: InstalmentGenerator

    private val today = LocalDate(2026, 2, 10)

    @BeforeEach
    fun setUpGenerator() {
        engine = newEngine()
        repository =
            ContractRepositoryImpl(
                engine,
                { LocalDateTime.parse("2026-02-10T08:00:00") },
            )
        generator = InstalmentGenerator(repository, engine.transactor)
        write { AccountingTestRows.shop(engine) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun generate(): Int = runBlocking { generator.generate(today) }

    private fun contract(
        name: String = "Miete Ladenlokal",
        interval: ContractInterval = ContractInterval.MONTHLY,
        dueDay: Int = 31,
        dueWeekday: Int? = null,
        endDate: LocalDateTime? = null,
        isActive: Boolean = true,
    ): Long =
        write {
            repository
                .create(
                    1,
                    ContractValues(
                        name = name,
                        interval = interval,
                        dueDay = dueDay,
                        dueWeekday = dueWeekday,
                        startDate = LocalDateTime.parse("2026-01-01T00:00:00"),
                        endDate = endDate,
                        expectedAmount = BigDecimal("1250.0000"),
                        isActive = isActive,
                    ),
                ).id
        }

    private fun dueDatesOf(contractId: Long) = write { repository.instalmentsFor(contractId) }.map { it.dueDate.toString() }

    @Test
    fun `it materialises the current period and the next as OPEN at the contract's amount`() {
        val id = contract()

        assertEquals(2, generate())

        val rows = write { repository.instalmentsFor(id) }
        assertEquals(listOf("2026-02-28T00:00", "2026-03-31T00:00"), rows.map { it.dueDate.toString() })
        assertTrue(rows.all { it.status == "OPEN" })
        assertTrue(rows.all { it.expectedAmount?.toPlainString() == "1250.0000" })
    }

    @Test
    fun `a second run creates nothing`() {
        val id = contract()
        generate()
        val before = write { repository.instalmentsFor(id) }

        assertEquals(0, generate())

        assertEquals(before, write { repository.instalmentsFor(id) })
    }

    @Test
    fun `inactive and expired contracts generate nothing`() {
        val inactive = contract(name = "Inaktiv", isActive = false)
        val expired = contract(name = "Abgelaufen", endDate = LocalDateTime.parse("2026-01-31T00:00:00"))

        assertEquals(0, generate())

        assertEquals(emptyList(), dueDatesOf(inactive))
        assertEquals(emptyList(), dueDatesOf(expired))
    }

    @Test
    fun `a weekly contract fills the month on its weekday`() {
        val id = contract(interval = ContractInterval.WEEKLY, dueDay = 1, dueWeekday = 3)

        assertEquals(4, generate())

        assertEquals(
            listOf("2026-02-04T00:00", "2026-02-11T00:00", "2026-02-18T00:00", "2026-02-25T00:00"),
            dueDatesOf(id),
        )
    }

    @Test
    fun `two contracts sharing a due date are independent`() {
        val rent = contract(name = "Miete")
        val lease = contract(name = "Leasing")

        assertEquals(4, generate())

        assertEquals(listOf("2026-02-28T00:00", "2026-03-31T00:00"), dueDatesOf(rent))
        assertEquals(listOf("2026-02-28T00:00", "2026-03-31T00:00"), dueDatesOf(lease))
    }
}
