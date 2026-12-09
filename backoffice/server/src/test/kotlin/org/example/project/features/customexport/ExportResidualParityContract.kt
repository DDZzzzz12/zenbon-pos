package org.example.project.features.customexport

import kotlinx.coroutines.runBlocking
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.db.DatabaseEngine
import org.example.project.features.customexport.ExportFixtures.Companion.ts
import org.example.project.features.customexport.data.query.ExportQuery
import org.example.project.features.customexport.data.query.ExportSqlRenderer
import org.example.project.features.customexport.data.query.OrderItem
import org.example.project.features.customexport.data.query.SelectItem
import org.example.project.features.customexport.data.repository.ExportQueryRepository
import org.example.project.features.customexport.domain.catalogue.ExportSubject
import org.example.project.features.customexport.domain.catalogue.subjects.IncomingInvoiceSubject
import org.example.project.features.customexport.domain.catalogue.subjects.SalesInvoiceSubject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The export's "Nur offene" toggles select exactly the rows accounting's shared open queries select, on a
 * real engine.
 *
 * The expected side is `AllocationQueue.sq`'s `selectOpenSalesInvoiceIds` / `selectOpenInvoiceIds`, run
 * unfiltered straight through [AccountingDatabases.create] on the engine's driver: the predicates written as
 * `OpenResidual`'s fragments. The actual side is the toggle's [ExportPredicate][
 * org.example.project.features.customexport.domain.catalogue.ExportPredicate] as the export runner renders
 * it ([ExportSqlRenderer], with the subject's always-joined paths), read by [ExportQueryRepository]. Both run
 * over the same fixture: `open_amount`, `amount_due` and the gross each NULL, `0.00`, `-5.00` or `12.50`,
 * every status, and on the incoming side no booking, an unpaid booking and a paid one. The same comparison also
 * runs in `:pos-server`'s `ExportResidualPredicatesTest`.
 *
 * Legs: [ExportResidualParitySqliteTest], [ExportResidualParityPostgresTest].
 */
abstract class ExportResidualParityContract {
    /** A fresh engine holding `invoice`, `invoice_booking` and `sales_invoice` in their production shapes. */
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var fixtures: ExportFixtures

    private val levels: List<String?> = listOf(null, "0.00", "-5.00", "12.50")

    @BeforeEach
    fun setUpParity() {
        engine = newEngine()
        fixtures = ExportFixtures(engine, ExportRunnerContract.productionTables)
    }

    @AfterEach
    fun closeParity() {
        engine.close()
        afterEngineClosed()
    }

    @Test
    fun `Nur offene on outgoing invoices selects the shared open query's invoices`() {
        seed {
            var id = 1L
            listOf("DRAFT", "ISSUED", "CANCELLED").forEach { status ->
                cascade { open, due, gross ->
                    salesInvoice(id, "AR-$id", status = status, total = gross, amountDue = due, openAmount = open)
                    id++
                }
            }
        }
        val expected =
            read {
                AccountingDatabases
                    .create(engine.driver)
                    .allocationQueueQueries
                    .selectOpenSalesInvoiceIds(1L, 0L, null, null, PAGE, 0L)
                    .executeAsList()
                    .sorted()
            }

        assertNonTrivial(expected, total = 3 * 64)
        assertEquals(expected, exportedIds(SalesInvoiceSubject.subject, "sales_invoice.open_only"))
    }

    @Test
    fun `Nur offene on incoming invoices selects the shared open query's invoices`() {
        seed {
            var id = 1L
            listOf(NO_BOOKING, UNPAID, PAID).forEach { booking ->
                cascade { open, due, gross ->
                    invoice(id, "ER-$id", total = gross, amountDue = due, openAmount = open)
                    if (booking != NO_BOOKING) invoiceBooking(id, id, paidAt = if (booking == PAID) ts("2026-09-20T00:00") else null)
                    id++
                }
            }
        }
        val expected =
            read {
                AccountingDatabases
                    .create(engine.driver)
                    .allocationQueueQueries
                    .selectOpenInvoiceIds(1L, 0L, null, null, PAGE, 0L)
                    .executeAsList()
                    .sorted()
            }

        assertNonTrivial(expected, total = 3 * 64)
        assertEquals(expected, exportedIds(IncomingInvoiceSubject.subject, "invoice.unpaid_only"))
    }

    /** Every (open, due, gross) combination of [levels]. */
    private fun cascade(row: (String?, String?, String?) -> Unit) =
        levels.forEach { open -> levels.forEach { due -> levels.forEach { gross -> row(open, due, gross) } } }

    /** The root ids the export's [toggle] keeps, rendered as the runner renders it, sorted. */
    private fun exportedIds(
        subject: ExportSubject,
        toggle: String,
    ): List<Long> {
        val query =
            ExportQuery(
                root = subject.root,
                joins = subject.alwaysJoined.flatMap { it.hops },
                select = listOf(SelectItem.Column(subject.root, "id")),
                where = subject.toggles.single { it.key == toggle }.predicate,
                orderBy = listOf(OrderItem(subject.root, "id", nullsLast = false)),
                limit = PAGE.toInt(),
            )
        val sql = ExportSqlRenderer(engine.kind).render(query)
        return read { ExportQueryRepository(engine).fetch(sql, listOf(null)) }
            .map { (it.single() as String).toLong() }
            .sorted()
    }

    private fun assertNonTrivial(
        selected: List<Long>,
        total: Int,
    ) {
        assertTrue(selected.isNotEmpty(), "the fixture must contain open rows, or the equality proves nothing")
        assertTrue(selected.size < total, "the fixture must contain closed rows, or the equality proves nothing")
    }

    private fun seed(block: ExportFixtures.() -> Unit) = runBlocking { engine.transactor.run(write = true) { fixtures.block() } }

    private fun <T> read(block: () -> T): T = runBlocking { engine.transactor.run { block() } }

    private companion object {
        /** Larger than either fixture, so one page holds every row. */
        const val PAGE = 1_000L

        const val NO_BOOKING = "NONE"
        const val UNPAID = "UNPAID"
        const val PAID = "PAID"
    }
}
