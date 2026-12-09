package org.example.project.features.salesinvoice

import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.salesinvoice.SalesInvoiceDto
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.nio.file.Files
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * Two concurrent issues of **one** draft on PostgreSQL READ COMMITTED (Decision 6 of the slice-7 plan).
 *
 * Both requests load the draft while it is still a `DRAFT`, then queue on the AR counter row — a side connection holds
 * that row lock until `pg_stat_activity` shows both blocked on it, so the interleaving is forced, not hoped for. The first draws number N, issues
 * and archives; the second then draws N+1. A guard that tests the status it read **before** the wait passes on its
 * stale view and re-issues the invoice as N+1: N stays consumed by no invoice (a §14 UStG gap) and N's archived PDF
 * row is orphaned. The issue must instead be a compare-and-set on `status = 'DRAFT'`: the second request finds the row
 * already `ISSUED`, is refused with 409 `SALES_INVOICE_IMMUTABLE`, and rolls back its number and its archive.
 *
 * A **Postgres** test on purpose: on SQLite the second writer cannot read the draft while the first holds it.
 * On TestDb since step 5 S4j (it ran in `postgresTest` on a bridge-wired app over a migration-built schema): the app
 * runs on the test's own Postgres database with the production engine; the side connection and the polls take
 * connections outside the engine's small pool, so the two blocked issues can never starve it.
 */
@Tag("testdb")
@DisplayName("Two concurrent issues of one draft: one number, one archive, the other refused (PostgreSQL)")
class SalesInvoiceConcurrentIssuePostgresTest {
    private fun service(): SalesInvoiceService = GlobalContext.get().get()

    private fun request(buyer: String) =
        SalesInvoiceDto.CreateStandaloneRequestDto(
            buyerName = buyer,
            buyerStreet = "Industriestr. 5",
            buyerZip = "10117",
            buyerCity = "Berlin",
            buyerCountry = "DE",
            serviceDate = "2026-08-16T10:00:00",
            lines =
                listOf(
                    SalesInvoiceDto.StandaloneLineInputDto(
                        itemName = "Raummiete",
                        quantity = "1",
                        grossUnitPrice = "119.00",
                        vatRate = "19.00",
                    ),
                ),
        )

    private suspend fun draft(buyer: String): Long = service().createStandaloneAsDto(request(buyer), createdBy = null).id

    private fun suffix(number: String?): Long = assertNotNull(number).substringAfterLast('-').toLong()

    private data class Row(
        val status: SalesInvoiceStatus,
        val number: String?,
        val documentId: Long?,
    )

    private lateinit var db: TestDbScope

    private fun row(id: Long): Row =
        db.sql.rows("SELECT status, invoice_number, document_id FROM sales_invoice WHERE id = ?", id).single().let {
            Row(SalesInvoiceStatus.valueOf(it["status"] as String), it["invoice_number"] as String?, (it["document_id"] as Number?)?.toLong())
        }

    private fun issuedWithoutDocument(): Long =
        db.sql.long("SELECT count(*) FROM sales_invoice WHERE status = ? AND document_id IS NULL", SalesInvoiceStatus.ISSUED)

    /** `OUTGOING_INVOICE` rows no invoice references. */
    private fun orphanArchives(): Int {
        val referenced = db.sql.longs("SELECT document_id FROM sales_invoice WHERE document_id IS NOT NULL").toSet()
        return db.sql.longs("SELECT id FROM documents WHERE file_type = ?", "OUTGOING_INVOICE").count { it !in referenced }
    }

    /** A connection to the test's database outside the engine's pool (the pool's underlying, unpooled data source). */
    private fun sideConnection(): java.sql.Connection = (db.db.dataSource as HikariDataSource).dataSource.connection

    @Test
    fun `a raced second issue of one draft is refused and leaves no gap and no orphan archive`() {
        val root = Files.createTempDirectory("sales-invoice-concurrent-issue").toFile()
        try {
            testDbApp(
                setupData = { it.seed.shop() },
                overrides = listOf(module { single<IShopConfigurationManager> { FailingConfigRefresh(root) } }),
            ) { _, scope ->
                db = scope
                race()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Polls until [expected] backends are blocked on a lock while running the AR counter's `UPDATE`: each issue reached
     * the number draw, so it has read the draft as it was before either committed. A fresh autocommit connection per
     * poll, because `pg_stat_activity` is snapshotted once per transaction.
     */
    private suspend fun awaitWaitersOnCounterRow(expected: Int) {
        withTimeout(30_000) {
            while (countCounterWaiters() < expected) delay(50)
        }
    }

    private fun countCounterWaiters(): Int =
        sideConnection().use { conn ->
            conn
                .prepareStatement(
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' " +
                        "AND datname = current_database() AND query LIKE '%ar_number_sequence%' AND pid <> pg_backend_pid()",
                ).use { st -> st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 } }
        }

    private suspend fun race() {
        val issuer: UUID = db.seed.admin(employeeNumber = "RACE01", username = "racer").id
        // A first issue seeds the year's counter row, so the side connection has a row to hold.
        val seeded = draft("Erstkunde GmbH")
        service().issue(seeded, issuer)
        val seededNumber = suffix(row(seeded).number)

        val raced = draft("Musterfirma GmbH")
        val side = sideConnection()
        val outcomes =
            try {
                side.autoCommit = false
                side.prepareStatement("UPDATE ar_number_sequence SET next_value = next_value").use { it.executeUpdate() }
                coroutineScope {
                    val first = async(Dispatchers.IO) { runCatching { service().issue(raced, issuer) } }
                    val second = async(Dispatchers.IO) { runCatching { service().issue(raced, issuer) } }
                    // Release the row only once both requests have loaded the draft and are queued on it.
                    awaitWaitersOnCounterRow(expected = 2)
                    side.commit()
                    withTimeout(60_000) { listOf(first.await(), second.await()) }
                }
            } finally {
                side.close()
            }

        val failures = outcomes.mapNotNull { it.exceptionOrNull() }
        assertEquals(1, failures.size, "exactly one of the two issues may succeed; got $outcomes")
        val refusal = assertIs<PosException>(failures.single(), "the raced issue must be refused, not fail otherwise")
        assertEquals(PosErrorCode.SALES_INVOICE_IMMUTABLE, refusal.code)
        assertEquals(409, refusal.httpStatus.value)

        val issued = row(raced)
        assertEquals(SalesInvoiceStatus.ISSUED, issued.status)
        assertEquals(seededNumber + 1, suffix(issued.number), "the raced invoice keeps the first number drawn for it")
        assertNotNull(issued.documentId)

        // The refused draw was returned: the next issue continues the sequence without a gap.
        val next = draft("Folgekunde GmbH")
        service().issue(next, issuer)
        assertEquals(seededNumber + 2, suffix(row(next).number), "a refused issue must not consume a §14 number")

        assertEquals(0L, issuedWithoutDocument(), "no ISSUED invoice without its archived document")
        assertEquals(0, orphanArchives(), "the refused issue left no archived PDF behind")
    }
}
