package org.example.project.features.printer

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.printer.PrinterDto
import org.example.project.core.domain.enums.setup.BeepMode
import org.example.project.core.domain.enums.setup.Language
import org.example.project.core.domain.enums.setup.PrinterType
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.features.printer.data.repository.PrintJobHistoryRepositoryImpl
import org.example.project.features.printer.data.repository.PrinterLocationRepositoryImpl
import org.example.project.features.printer.domain.models.NewPrintJob
import org.example.project.features.printer.domain.models.PrintJobHistoryRecord
import org.example.project.features.printer.domain.models.PrinterLocationChange
import org.example.project.features.printer.domain.models.PrinterSetupChange
import org.example.project.features.printer.domain.repository.PrintJobHistoryRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Behaviour [PrintJobHistoryRepositoryImpl] must show on every engine; each call runs in the engine's write
 * transaction. The clock is injected, so `printed_at` is the test's.
 */
abstract class PrintJobHistoryRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: PrintJobHistoryRepository
    private var clock = at(12, 0)
    private var bar = 0L
    private var kitchen = 0L

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = PrintJobHistoryRepositoryImpl(engine) { clock }
        bar = location("Bar")
        kitchen = location("Kitchen")
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun location(name: String): Long =
        write {
            PrinterLocationRepositoryImpl(engine)
                .create(
                    PrinterLocationChange(
                        printerLocation = name,
                        printBill = true,
                        language = Language.GERMAN,
                        beepMode = BeepMode.DISABLED,
                        setup = PrinterSetupChange(PrinterType.NETWORK, name, "10.0.0.5", 9100, false, null),
                        categoryIds = emptyList(),
                    ),
                ).id
        }

    private fun at(
        hour: Int,
        minute: Int,
        second: Int = 0,
    ) = LocalDateTime(2026, 11, 7, hour, minute, second)

    private fun job(
        documentId: String,
        locationId: Long? = null,
        status: PrinterDto.PrintJobStatus = PrinterDto.PrintJobStatus.SUCCESS,
    ) = NewPrintJob(
        printType = PrinterDto.PrintType.BILL,
        printerType = PrinterType.NETWORK,
        documentId = documentId,
        status = status,
        errorMessage = null,
        printedBy = "M001",
        printerLocationId = locationId,
    )

    /** Records [job] stamped [printedAt]; returns its id. */
    private fun record(
        job: NewPrintJob,
        printedAt: LocalDateTime = at(12, 0),
    ): Long {
        clock = printedAt
        return write { repository.createPrintJob(job) }
    }

    private fun all(): List<PrintJobHistoryRecord> = write { repository.listByDateRange(at(0, 0), at(23, 59, 59), 100) }

    @Test
    fun `create returns the id and round-trips every field with the joined location name`() {
        val id =
            record(
                NewPrintJob(
                    printType = PrinterDto.PrintType.REFERENCE_PRINT,
                    printerType = PrinterType.IPP,
                    documentId = "table-7",
                    status = PrinterDto.PrintJobStatus.FAILED,
                    errorMessage = "paper out",
                    printedBy = "K042",
                    printerLocationId = bar,
                ),
                at(9, 30, 15),
            )
        assertEquals(
            listOf(
                PrintJobHistoryRecord(
                    id = id,
                    printType = PrinterDto.PrintType.REFERENCE_PRINT,
                    printerType = PrinterType.IPP,
                    documentId = "table-7",
                    status = PrinterDto.PrintJobStatus.FAILED,
                    errorMessage = "paper out",
                    printedAt = at(9, 30, 15),
                    printedBy = "K042",
                    printerLocationId = bar,
                    printerLocationName = "Bar",
                ),
            ),
            all(),
        )
    }

    @Test
    fun `a job without a location has neither a location id nor a name`() {
        val id = record(job("bill-1"))
        val stored = all().single()
        assertEquals(id, stored.id)
        assertEquals(null, stored.printerLocationId)
        assertEquals(null, stored.printerLocationName)
    }

    @Test
    fun `an unknown location id is a foreign-key violation`() {
        val failure = assertFailsWith<Throwable> { record(job("bill-1", locationId = 99_999)) }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `listByDateRange includes both ends, lists newest first and breaks ties by id descending`() {
        record(job("before"), at(9, 59, 59))
        val start = record(job("start"), at(10, 0))
        val tieA = record(job("tie-a"), at(11, 0))
        val tieB = record(job("tie-b"), at(11, 0))
        val end = record(job("end"), at(12, 0))
        record(job("after"), at(12, 0, 1))

        val listed = write { repository.listByDateRange(at(10, 0), at(12, 0), 50) }
        assertEquals(listOf(end, tieB, tieA, start), listed.map { it.id })
    }

    @Test
    fun `listByDateRange returns at most limit jobs, the newest`() {
        record(job("a"), at(10, 0))
        val b = record(job("b"), at(11, 0))
        val c = record(job("c"), at(12, 0))

        assertEquals(listOf(c, b), write { repository.listByDateRange(at(0, 0), at(23, 0), 2) }.map { it.id })
    }

    @Test
    fun `listByLocation returns only that location's jobs in the range`() {
        val barEarly = record(job("bar-1", bar), at(10, 0))
        record(job("kitchen-1", kitchen), at(10, 30))
        record(job("none"), at(10, 45))
        val barLate = record(job("bar-2", bar), at(11, 0))
        record(job("bar-outside", bar), at(13, 0))

        val listed = write { repository.listByLocation(bar, at(10, 0), at(12, 0), 50) }
        assertEquals(listOf(barLate, barEarly), listed.map { it.id })
        assertEquals(setOf("Bar"), listed.map { it.printerLocationName }.toSet())
        assertEquals(listOf(barLate), write { repository.listByLocation(bar, at(10, 0), at(12, 0), 1) }.map { it.id })
    }
}
