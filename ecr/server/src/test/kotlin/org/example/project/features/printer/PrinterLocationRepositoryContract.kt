package org.example.project.features.printer

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.setup.BeepMode
import org.example.project.core.domain.enums.setup.IppDocumentFormat
import org.example.project.core.domain.enums.setup.Language
import org.example.project.core.domain.enums.setup.PrinterType
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.printer.data.repository.PrinterConfigurationRepositoryImpl
import org.example.project.features.printer.data.repository.PrinterLocationRepositoryImpl
import org.example.project.features.printer.domain.models.PrinterLocationChange
import org.example.project.features.printer.domain.models.PrinterLocationRecord
import org.example.project.features.printer.domain.models.PrinterSetupChange
import org.example.project.features.printer.domain.repository.PrinterConfigurationRepository
import org.example.project.features.printer.domain.repository.PrinterLocationRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [PrinterLocationRepositoryImpl] and [PrinterConfigurationRepositoryImpl] must show on every engine; each
 * call runs in the engine's write transaction.
 */
abstract class PrinterLocationRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: PrinterLocationRepository
    private lateinit var configuration: PrinterConfigurationRepository
    private var c1 = 0L
    private var c2 = 0L

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = PrinterLocationRepositoryImpl(engine)
        configuration = PrinterConfigurationRepositoryImpl(engine)
        c1 = write { EcrTestSeeds.productCategory(engine.driver) }
        c2 = write { EcrTestSeeds.productCategory(engine.driver) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun setup(
        default: Boolean? = false,
        port: Int? = 9100,
        type: PrinterType = PrinterType.NETWORK,
        ipp: IppDocumentFormat? = null,
    ) = PrinterSetupChange(type, "Bon", "10.0.0.5", port, default, ipp)

    private fun change(
        name: String,
        categories: List<Long> = emptyList(),
        setup: PrinterSetupChange = setup(),
        language: Language = Language.GERMAN,
        beep: BeepMode = BeepMode.DISABLED,
    ) = PrinterLocationChange(name, printBill = true, language = language, beepMode = beep, setup = setup, categoryIds = categories)

    private fun add(
        name: String,
        categories: List<Long> = emptyList(),
        setup: PrinterSetupChange = setup(),
    ): PrinterLocationRecord = write { repository.create(change(name, categories, setup)) }

    @Test
    fun `create keeps the existing categories ordered by id and drops an unknown id`() {
        val created = add("Kitchen", listOf(c2, 99_999, c1))
        assertEquals(listOf(c1, c2), created.categoryIds)
        assertEquals(listOf(c1, c2), assertNotNull(write { repository.findById(created.id) }).categoryIds)
    }

    @Test
    fun `create round-trips every field and activates the location`() {
        val created =
            write {
                repository.create(
                    change(
                        "Bar",
                        listOf(c1),
                        setup(default = null, port = null, type = PrinterType.IPP, ipp = IppDocumentFormat.PDF),
                        Language.ENGLISH,
                        BeepMode.LONG,
                    ),
                )
            }
        val found = assertNotNull(write { repository.findById(created.id) })
        assertEquals(created, found)
        assertEquals("Bar", found.printerLocation)
        assertTrue(found.printBill)
        assertTrue(found.isActive)
        assertEquals(Language.ENGLISH, found.language)
        assertEquals(BeepMode.LONG, found.beepMode)
        assertEquals(PrinterType.IPP, found.setup.printerType)
        assertEquals("Bon", found.setup.printerName)
        assertEquals("10.0.0.5", found.setup.printerIp)
        assertNull(found.setup.printerPort)
        assertNull(found.setup.defaultPrinter)
        assertEquals(IppDocumentFormat.PDF, found.setup.ippDocumentFormat)
    }

    @Test
    fun `a duplicate name violates the unique index`() {
        add("Kitchen")
        val failure = assertFailsWith<Throwable> { add("Kitchen") }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `update replaces the category set and clears it with an empty list`() {
        val created = add("Kitchen", listOf(c1))
        val replaced = assertNotNull(write { repository.update(created.id, change("Kitchen2", listOf(c2), setup(default = true, port = 9200))) })
        assertEquals(listOf(c2), replaced.categoryIds)
        assertEquals("Kitchen2", replaced.printerLocation)
        assertEquals(9200, replaced.setup.printerPort)
        assertEquals(true, replaced.setup.defaultPrinter)
        assertEquals(created.setup.id, replaced.setup.id)
        val cleared = assertNotNull(write { repository.update(created.id, change("Kitchen2", emptyList())) })
        assertEquals(emptyList(), cleared.categoryIds)
    }

    @Test
    fun `update of an unknown location is null`() {
        assertNull(write { repository.update(404, change("X")) })
    }

    @Test
    fun `setActive switches the flag and reports an unknown id`() {
        val created = add("Kitchen")
        assertTrue(write { repository.setActive(created.id, false) })
        assertFalse(assertNotNull(write { repository.findById(created.id) }).isActive)
        assertTrue(write { repository.setActive(created.id, true) })
        assertTrue(assertNotNull(write { repository.findById(created.id) }).isActive)
        assertFalse(write { repository.setActive(404, false) })
    }

    @Test
    fun `list hides inactive locations and orders by id`() {
        val zeta = add("Zeta")
        val alpha = add("Alpha")
        val mid = add("Mid")
        write { repository.setActive(alpha.id, false) }
        assertEquals(listOf(zeta.id, mid.id), write { repository.list(false) }.map { it.id })
        assertEquals(listOf(zeta.id, alpha.id, mid.id), write { repository.list(true) }.map { it.id })
    }

    @Test
    fun `nameExists with and without an excluded id`() {
        val kitchen = add("Kitchen")
        val bar = add("Bar")
        assertTrue(write { repository.nameExists("Kitchen") })
        assertFalse(write { repository.nameExists("Kitchen", excludeId = kitchen.id) })
        assertTrue(write { repository.nameExists("Kitchen", excludeId = bar.id) })
        assertFalse(write { repository.nameExists("Nope") })
    }

    @Test
    fun `findBySetupId finds the location that uses the setup`() {
        add("Kitchen")
        val bar = add("Bar")
        assertEquals(bar, write { repository.findBySetupId(bar.setup.id) })
        assertNull(write { repository.findBySetupId(404) })
    }

    @Test
    fun `locationsByCategoryIds returns active and inactive locations ordered by id`() {
        val zeta = add("Zeta", listOf(c1, c2))
        val alpha = add("Alpha", listOf(c1))
        val other = add("Other", listOf(c2))
        write { repository.setActive(zeta.id, false) }
        val byCategory = write { repository.locationsByCategoryIds(listOf(c1.toInt())) }
        assertEquals(setOf(c1.toInt()), byCategory.keys)
        assertEquals(listOf(zeta.id, alpha.id), byCategory.getValue(c1.toInt()).map { it.id })
        assertFalse(byCategory.getValue(c1.toInt()).first().isActive)
        val both = write { repository.locationsByCategoryIds(listOf(c2.toInt(), c1.toInt(), 99_999)) }
        assertEquals(listOf(zeta.id, other.id), both.getValue(c2.toInt()).map { it.id })
        assertEquals(setOf(c1.toInt(), c2.toInt()), both.keys)
        assertEquals(emptyMap(), write { repository.locationsByCategoryIds(emptyList()) })
    }

    @Test
    fun `getDefaultPrinter is the lowest-id default and getPrinterById reads a setup`() {
        assertNull(write { configuration.getDefaultPrinter() })
        add("First", setup = setup(default = false))
        val second = add("Second", setup = setup(default = true))
        add("Third", setup = setup(default = true))
        assertEquals(second.setup, write { configuration.getDefaultPrinter() })
        assertEquals(second.setup, write { configuration.getPrinterById(second.setup.id) })
        assertNull(write { configuration.getPrinterById(404) })
    }
}
