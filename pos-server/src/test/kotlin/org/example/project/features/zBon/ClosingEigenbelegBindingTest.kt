package org.example.project.features.zBon

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.zBon.data.service.ClosingEigenbelegForecast
import org.example.project.features.zBon.domain.service.ZBonService
import org.example.project.testutils.seed.SeededTippedDay.Sale
import org.example.project.testutils.seed.closing.fundFirstShop
import org.example.project.testutils.seed.zbon.ClosingForecastRig
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * How a Z-Bon closing binds the Eigenbelege it rendered before its transaction (lead ruling 6, (A″)), on TestDb: renders
 * with no transaction open and records in the closing's transaction; restarts before its first insert when the
 * Ladenkasse moved (or the clock crossed a month) during the render, so no id is ever burned; gives up with a 409
 * after five attempts; and treats a writer that disagrees with the forecast as a defect (500).
 *
 * The day ([fullDay]): anna 20.00 + 5.00 tip by card and ben 20.00 + 2.00 in cash, the Ladenkasse funded 2.00 and a
 * Tresor funded 10.00 and set as the daily Geldtransit target; the full closing ([full]) pays anna 5.00 in cash,
 * settles ben's 2.00 by bank/payroll, takes a 3.00 top-up from the Tresor and counts 23.90: six Eigenbelege.
 */
@DisplayName("Z-Bon closing: the in-closing Eigenbelege rendered before the transaction and bound in it")
@Tag("testdb")
class ClosingEigenbelegBindingTest {
    @TempDir
    lateinit var docRoot: File

    private val harness = ClosingForecastRig(DEVICE, "CEB")
    private var tresor = 0L

    /** The tables whose ids the closing assigns, with their id column. */
    private val idTables =
        linkedMapOf(
            "kassenbuch_header" to "id",
            "kassenbuch_line_item" to "id",
            "documents" to "id",
            "zbon" to "zbon_id",
            "employee_tip_payout" to "id",
            "tax_group" to "id",
            "zbon_payment_summary" to "id",
            "zbon_promotion_summary" to "id",
            "employee_zbon_summary" to "id",
            "employee_zbon_payment_breakdown" to "id",
        )

    @Test
    fun `every in-closing Eigenbeleg is rendered with no transaction open and recorded in the closing's transaction`() =
        day { client ->
            assertEquals("201", full(client))
            assertEquals(6, harness.docs.renders.get())
            assertEquals(harness.docs.rendered, harness.docs.recorded)
            assertEquals(emptyList(), harness.docs.violations)
        }

    @Test
    fun `a plain closing runs no pre-check and renders nothing before the commit`() =
        day(routeToSafe = false) { client ->
            assertEquals("201", harness.reply(harness.fixture.closeWith(client, ZBonDto.CreateZBonRequestDto())))
            assertEquals(emptyList(), harness.forecasts, "no forecast at all: a closing without a signer books no Eigenbeleg in itself")
            assertEquals(0, harness.docs.renders.get())
        }

    @Test
    fun `two consecutive closings leave no id gap`() =
        day { client ->
            val before = idTables.mapValues { (table, id) -> maxId(table, id) }
            assertEquals("201", full(client))
            // Ordinary Kassenbuch entries between the two closings, and the next day's sales.
            harness.clock.at("2026-03-03T09:00")
            harness.db.seed.fundFirstShop("1.00")
            harness.db.seed.fundFirstShop("2.50", tresor)
            harness.fixture.sell(Sale("anna", "5.00", byCard = true))
            harness.fixture.sell(Sale("ben", "2.00"))
            harness.clock.at("2026-03-03T22:00")
            assertEquals("201", full(client, counted = "30.00"))
            // `kassenbuch_header.id` is the DSFinV-K BON_ID (`KB-<id>`): no gap in it means consecutive BON_IDs.
            assertNoIdGap(before)
        }

    @Test
    fun `a superseded closing burns no id`() =
        day { client ->
            val before = idTables.mapValues { (table, id) -> maxId(table, id) }
            val filesBefore = harness.files()
            harness.docs.beforeRender = { n -> if (n == 1) harness.db.seed.fundFirstShop("1.00") }
            val beforeEntries = maxId("kassenbuch_header")
            assertEquals("201", full(client, counted = "24.90"))
            assertNoIdGap(before)
            assertEquals(4, harness.forecasts.size, "two pre-checks, two binds: one restart")
            assertTrue(harness.forecasts[0] != harness.forecasts[1], "the first bind saw the deposit")
            assertEquals(harness.forecasts[2], harness.forecasts[3])
            assertEquals(12, harness.docs.renders.get(), "the second attempt rendered again")
            assertEquals(harness.contentsOf(harness.forecasts[2]), harness.docs.recorded, "the second attempt's Eigenbelege were bound")
            // Each in-closing leg carries the Beleg-Nr of the Eigenbeleg recorded for it, in booking order.
            val legNumbers =
                rows(
                    "SELECT beleg_nr FROM kassenbuch_header WHERE id > $beforeEntries AND linked_document_id IN " +
                        "(SELECT id FROM documents WHERE file_type = 'EIGENBELEG') ORDER BY linked_document_id",
                )
            assertEquals(harness.docs.recorded.map { it.belegNr }, legNumbers)
            assertEquals(13, harness.files() - filesBefore, "12 Eigenbelege and the Z-Bon PDF")
            assertEquals(7, count("documents WHERE id > ${before.getValue("documents")}"), "the first attempt's six files have no row")
        }

    @Test
    fun `five supersessions end in the 409 and write nothing`() =
        day { client ->
            val before = idTables.mapValues { (table, id) -> maxId(table, id) }
            val failedAudits = count("transaction_audit_log WHERE operation = 'CREATE_REPORT' AND reason <> 'Success'")
            var rounds = 0
            harness.docs.beforeRender = { n ->
                // The first render of every attempt (six Eigenbelege each, while the deposit is not yet seen).
                if ((n - 1) % 6 == 0 && rounds < 5) {
                    rounds += 1
                    harness.db.seed.fundFirstShop("1.00")
                }
            }
            assertEquals(
                "409 VALIDATION_FAILED: The Ladenkasse changed while the closing's Eigenbelege were rendered; please try again",
                full(client),
            )
            assertEquals(10, harness.forecasts.size, "five pre-checks and five binds")
            assertEquals(30, harness.docs.renders.get(), "five render rounds")
            assertEquals(0, count("zbon"))
            assertEquals(
                failedAudits + 1,
                count("transaction_audit_log WHERE operation = 'CREATE_REPORT' AND reason <> 'Success'"),
                "CREATE_REPORT audited FAILED",
            )
            // The session lock was released: a Kassenbuch write books at once.
            harness.db.seed.fundFirstShop("0.10")
            harness.docs.beforeRender = null
            harness.forecasts.clear()
            assertEquals("201", full(client, counted = "29.00"))
            assertEquals("1", scalar("SELECT MAX(zbon_nummer) FROM zbon"), "the next closing gets Z-Nr 1")
            assertNoIdGap(before)
        }

    @Test
    fun `a refusal the forecast decides renders nothing`() =
        day { client ->
            assertEquals("201", full(client))
            val renders = harness.docs.renders.get()
            harness.clock.at("2026-03-02T22:30")
            assertEquals(
                "400 ZBON_NOTHING_TO_CLOSE: No open business to close for Z-report",
                harness.reply(harness.fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(countedAmount = "1.00"))),
            )
            assertEquals(renders, harness.docs.renders.get())
        }

    /** Q6 (a): the open table is refused in the bind, after the render; the files stay, with no row and no burned id. */
    @Test
    fun `a refusal the forecast does not decide renders, writes no row and burns no id`() =
        day(seedMore = { fixture.leaveTableOpen() }) { client ->
            val documents = count("documents")
            val headers = maxId("kassenbuch_header")
            val files = harness.files()
            assertEquals(
                "409 ZBON_TABLES_OPEN: Table CEBOPEN is occupied by open items - cannot create Z-report",
                full(client),
            )
            assertEquals(6, harness.docs.renders.get(), "the forecast was rendered")
            assertEquals(6, harness.files() - files, "its files are left in the storage")
            assertEquals(documents, count("documents"), "no documents row")
            harness.db.seed.fundFirstShop("1.00")
            assertEquals(headers + 1, maxId("kassenbuch_header"), "the next entry takes the next id: none was burned")
        }

    /**
     * A test forecaster gets the count's description wrong, in the pre-check and the bind alike: the bind's comparison
     * passes (the two forecasts agree), the count's writer asks for its real content, and `BoundEigenbelege` refuses
     * with an `IllegalStateException`: a 500, and the transaction rolls back whole.
     */
    @Test
    fun `a forecast that disagrees with its writer is a 500 and writes nothing`() =
        day { client ->
            harness.adjust = { forecast ->
                when (forecast) {
                    is ClosingEigenbelegForecast.Contents ->
                        forecast.copy(
                            contents =
                                forecast.contents.map {
                                    if (it.entryType == KassenbuchEntryType.CASH_SURPLUS.displayName) it.copy(description = "a forecast defect") else it
                                },
                        )
                    ClosingEigenbelegForecast.Refused -> forecast
                }
            }
            val headers = count("kassenbuch_header")
            val documents = count("documents")
            val reply = full(client)
            assertTrue(reply.startsWith("500 "), reply)
            assertEquals(2, harness.forecasts.size, "the bind's comparison passed: one attempt")
            assertEquals(0, count("zbon"))
            assertEquals(headers, count("kassenbuch_header"))
            assertEquals(documents, count("documents"))
        }

    /**
     * Q5 (b): the pre-check forecasts at 2026-03-31 23:59, the bind's booking instant is 2026-04-01 00:00:01 (the
     * clock moves during the first render). The date and the month's numbers differ, so the closing restarts before
     * any insert, books April's numbers and burns no id.
     */
    @Test
    fun `a month boundary between the pre-check and the bind restarts before any insert`() =
        day(at = "2026-03-31T23:59") { client ->
            val before = idTables.mapValues { (table, id) -> maxId(table, id) }
            harness.docs.beforeRender = { n -> if (n == 1) harness.clock.at("2026-04-01T00:00:01") }
            assertEquals("201", full(client))
            assertEquals(4, harness.forecasts.size, "one restart")
            assertTrue(harness.contentsOf(harness.forecasts[0]).all { it.date == "31.03.2026" })
            assertTrue(harness.contentsOf(harness.forecasts[2]).all { it.date == "01.04.2026" && it.belegNr.startsWith("2026-04-") })
            assertEquals("01.04.2026", scalar("SELECT beleg_datum FROM kassenbuch_header WHERE is_zbon_aggregate = TRUE"))
            assertNoIdGap(before)
        }

    /** The first attempt is superseded; the request is cancelled during its bind, which completes; the next attempt never starts. */
    @Test
    fun `a request cancelled between attempts writes nothing`() =
        day { _ ->
            val headers = count("kassenbuch_header")
            harness.docs.beforeRender = { n -> if (n == 1) harness.db.seed.fundFirstShop("1.00") }
            var job: Job? = null
            harness.onForecast = { n -> if (n == 2) job?.cancel() }
            var outcome = "returned"
            coroutineScope {
                job =
                    launch(Dispatchers.Default) {
                        try {
                            serviceClosing()
                        } catch (e: CancellationException) {
                            outcome = "cancelled"
                            throw e
                        }
                    }
                job?.join()
            }
            assertEquals("cancelled", outcome)
            assertEquals(2, harness.forecasts.size, "the second pre-check never ran")
            assertEquals(0, count("zbon"))
            assertEquals(headers + 1, count("kassenbuch_header"), "only the test's own deposit")
        }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────

    private fun day(
        routeToSafe: Boolean = true,
        at: String = "2026-03-02T22:00",
        seedMore: ClosingForecastRig.() -> Unit = {},
        block: suspend (HttpClient) -> Unit,
    ) {
        harness.docRoot = docRoot
        harness.run(seed = {
            seedDay(listOf(Sale("anna", "5.00", byCard = true), Sale("ben", "2.00")))
            tresor = if (routeToSafe) fixture.routeTakingsToSafe() else fixture.createBook("Tresor")
            fixture.fund(tresor, "10.00")
            seedMore()
        }) { client ->
            harness.clock.at(at)
            block(client)
        }
    }

    private suspend fun full(
        client: HttpClient,
        counted: String = "23.90",
    ): String =
        harness.reply(
            harness.fixture.closeWith(
                client,
                ZBonDto.CreateZBonRequestDto(
                    countedAmount = counted,
                    tipPayouts = listOf(harness.cash("anna", "5.00"), harness.bank("ben", "2.00")),
                    topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresor, amount = "3.00"),
                ),
            ),
        )

    private suspend fun serviceClosing(): Any {
        val admin =
            harness.db.seed
                .employeeByUsername("admin")
                .id
                .toString()
        return GlobalContext.get().get<ZBonService>().createReport(
            employeeId = admin,
            deviceId = DEVICE,
            countedAmount = "23.90",
            tipPayouts = listOf(harness.cash("anna", "5.00"), harness.bank("ben", "2.00")),
            heldCapabilities = Capability.entries.toSet(),
            topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresor, amount = "3.00"),
        )
    }

    /** Every table's ids written since [before] are contiguous: `MAX − MIN + 1 = COUNT` and the first is `before + 1`. */
    private fun assertNoIdGap(before: Map<String, Long>) {
        idTables.forEach { (table, id) ->
            val ids = idsAbove(table, before.getValue(table), id)
            if (ids.isEmpty()) return@forEach
            assertEquals((before.getValue(table) + 1..ids.last()).toList(), ids, "$table has an id gap")
        }
    }

    private fun rows(sql: String): List<String> =
        harness.db.sql
            .strings(sql)
            .map { checkNotNull(it) }

    private fun count(from: String): Int = harness.count(from)

    private fun maxId(
        table: String,
        id: String = "id",
    ): Long = harness.maxId(table, id)

    private fun scalar(sql: String): String? = harness.scalar(sql)

    private fun idsAbove(
        table: String,
        after: Long,
        id: String = "id",
    ): List<Long> = harness.idsAbove(table, after, id)

    private companion object {
        const val DEVICE = "closing-binding-device"
    }
}
