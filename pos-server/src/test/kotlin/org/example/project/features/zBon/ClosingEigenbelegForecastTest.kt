package org.example.project.features.zBon

import io.ktor.client.HttpClient
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.features.zBon.data.service.ClosingEigenbelegForecast
import org.example.project.features.zBon.domain.service.ZBonService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.SeededTippedDay.Sale
import org.example.project.testutils.seed.closing.execSql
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
 * The closing's forecast of its in-closing Eigenbelege (lead ruling 6, (A″)), on real closings (TestDb): for each shape of
 * closing, the pre-check's forecast, the bind's re-derived forecast and the contents the writers recorded are one and
 * the same list, in booking order; the forecast writes nothing; it is `Refused` exactly where the closing refuses, and
 * the bind then raises the closing's own refusal.
 */
@DisplayName("Z-Bon closing: the in-closing Eigenbelege forecast from reads")
@Tag("testdb")
class ClosingEigenbelegForecastTest {
    @TempDir
    lateinit var docRoot: File

    private val harness = ClosingForecastRig(DEVICE, "CEF")

    private val cashDay = listOf(Sale("anna", "0.00"))
    private val tippedCashDay = listOf(Sale("anna", "5.00"))
    private val cardTipDay = listOf(Sale("anna", "5.00", byCard = true))

    // ── forecast == what the writers book ───────────────────────────────────────────────────────

    @Test
    fun `count only, a surplus`() =
        assertForecastBinds(seed = {
            seedDay(cashDay)
        }, request = { ZBonDto.CreateZBonRequestDto(countedAmount = "23.00") }, eigenbelege = 1)

    @Test
    fun `count only, a shortage`() =
        assertForecastBinds(seed = {
            seedDay(cashDay)
        }, request = { ZBonDto.CreateZBonRequestDto(countedAmount = "21.00") }, eigenbelege = 1)

    @Test
    fun `count only, an exact drawer books none`() =
        assertForecastBinds(seed = { seedDay(cashDay) }, request = { ZBonDto.CreateZBonRequestDto(countedAmount = "22.00") }, eigenbelege = 0)

    @Test
    fun `payouts only`() =
        assertForecastBinds(
            seed = { seedDay(tippedCashDay) },
            request = { ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(cash("anna", "5.00"))) },
            eigenbelege = 1,
        )

    @Test
    fun `top-up and payouts`() {
        var tresor = 0L
        assertForecastBinds(
            seed = {
                seedDay(cardTipDay)
                tresor = fixture.createBook("Tresor")
                fixture.fund(tresor, "10.00")
            },
            request = {
                ZBonDto.CreateZBonRequestDto(
                    tipPayouts = listOf(cash("anna", "5.00")),
                    topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresor, amount = "3.00"),
                )
            },
            eigenbelege = 3,
        )
    }

    @Test
    fun `Geldtransit only`() =
        assertForecastBinds(seed = {
            seedDay(cashDay).also { fixture.routeTakingsToSafe() }
        }, request = { ZBonDto.CreateZBonRequestDto() }, eigenbelege = 2)

    @Test
    fun `Geldtransit with amount 0 books none`() =
        assertForecastBinds(
            // No float: an unswept deposit is cash revenue the Geldtransit would move.
            seed = { seedDay(listOf(Sale("anna", "0.00", byCard = true)), float = null).also { fixture.routeTakingsToSafe() } },
            request = { ZBonDto.CreateZBonRequestDto() },
            eigenbelege = 0,
        )

    @Test
    fun `Geldtransit into the top-up's source book`() {
        var tresor = 0L
        assertForecastBinds(
            seed = {
                seedDay(cardTipDay)
                tresor = fixture.routeTakingsToSafe()
                fixture.fund(tresor, "10.00")
            },
            request = {
                ZBonDto.CreateZBonRequestDto(
                    tipPayouts = listOf(cash("anna", "5.00")),
                    topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresor, amount = "8.00"),
                )
            },
            eigenbelege = 5,
        )
        // The Tresor's two numbers of the closing: the top-up's OUT leg, then the Geldtransit's IN leg.
        val recorded = harness.docs.recorded
        assertEquals(listOf("2026-03-0002", "2026-03-0003"), listOf(recorded[0].belegNr, recorded[4].belegNr))
    }

    @Test
    fun `the full closing`() {
        var tresor = 0L
        assertForecastBinds(
            seed = {
                seedDay(listOf(Sale("anna", "5.00", byCard = true), Sale("ben", "2.00")))
                tresor = fixture.routeTakingsToSafe()
                fixture.fund(tresor, "10.00")
            },
            request = {
                ZBonDto.CreateZBonRequestDto(
                    countedAmount = "23.90",
                    tipPayouts = listOf(cash("anna", "5.00"), bank("ben", "2.00")),
                    topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresor, amount = "3.00"),
                )
            },
            eigenbelege = 6,
        )
    }

    /**
     * The Ladenkasse's newest entry before the closing is booked by another shop: the count's expected drawer is the
     * book's chain after the closing's own aggregate either way, which is the closing's own entry.
     */
    @Test
    fun `a fiscal book whose newest entry belongs to another shop`() =
        assertForecastBinds(
            seed = {
                seedDay(cashDay)
                val other =
                    harness.db.seed
                        .shop(shopName = "Other Shop")
                        .shopId
                exec("UPDATE kassenbuch_header SET shop_id = $other WHERE id = (SELECT MAX(id) FROM kassenbuch_header)")
            },
            request = { ZBonDto.CreateZBonRequestDto(countedAmount = "25.00") },
            eigenbelege = 1,
        )

    // ── the forecast writes nothing ─────────────────────────────────────────────────────────────

    /**
     * While the first Eigenbeleg renders, the pre-check's forecast has run and the bind has not: every counted table is
     * as before the closing. The closing's first rows then take the ids right after the ones before it, so neither the
     * forecast nor anything before the bind used one up (the probe is the closing's own inserts).
     */
    @Test
    fun `the forecast writes nothing`() {
        var tresor = 0L
        harness.docRoot = docRoot
        harness.run(seed = {
            seedDay(listOf(Sale("anna", "5.00", byCard = true), Sale("ben", "2.00")))
            tresor = fixture.routeTakingsToSafe()
            fixture.fund(tresor, "10.00")
        }) { client ->
            val tables = listOf("zbon", "kassenbuch_header", "kassenbuch_line_item", "documents", "employee_tip_payout", "tax_group", "cash_book")
            val idOf = mapOf("zbon" to "zbon_id")
            val before = tables.associateWith { count(it) }
            val maxBefore = tables.associateWith { maxId(it, idOf[it] ?: "id") }
            var duringRender: Map<String, Int>? = null
            harness.docs.beforeRender = { n -> if (n == 1) duringRender = tables.associateWith { count(it) } }
            val response =
                harness.fixture.closeWith(
                    client,
                    ZBonDto.CreateZBonRequestDto(
                        countedAmount = "23.90",
                        tipPayouts = listOf(harness.cash("anna", "5.00"), harness.bank("ben", "2.00")),
                        topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresor, amount = "3.00"),
                    ),
                )
            assertEquals("201", harness.reply(response))
            assertEquals(before, duringRender, "nothing was written before the bind")
            listOf("zbon", "kassenbuch_header", "documents", "employee_tip_payout", "tax_group").forEach { table ->
                assertEquals(
                    maxBefore.getValue(table) + 1,
                    idsAbove(table, maxBefore.getValue(table), idOf[table] ?: "id").first(),
                    "$table: the closing's first row takes the next id",
                )
            }
        }
    }

    // ── Refused exactly where the closing refuses ───────────────────────────────────────────────

    @Test
    fun `Refused - an unknown closer, then the closing's 404`() =
        assertRefused(seed = { seedDay(cashDay) }, expected = "404 EMPLOYEE_NOT_FOUND: Employee not found: $UNKNOWN") { _ ->
            refusalOf { serviceClosing(UNKNOWN, ZBonDto.CreateZBonRequestDto(countedAmount = "23.00")) }
        }

    @Test
    fun `Refused - nothing to close`() =
        assertRefused(
            seed = { seedDay(cashDay) },
            before = { client -> assertEquals("201", harness.reply(harness.fixture.closeWith(client, ZBonDto.CreateZBonRequestDto()))) },
            expected = "400 ZBON_NOTHING_TO_CLOSE: No open business to close for Z-report",
        ) { client -> harness.reply(harness.fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(countedAmount = "2.00"))) }

    @Test
    fun `Refused - an overlapping period`() =
        assertRefused(
            seed = { seedDay(cashDay) },
            before = { client ->
                assertEquals("201", harness.reply(harness.fixture.closeWith(client, ZBonDto.CreateZBonRequestDto())))
                harness.clock.at("2026-03-03T22:00")
                harness.db.seed.fundFirstShop("1.00")
                assertEquals("201", harness.reply(harness.fixture.closeWith(client, ZBonDto.CreateZBonRequestDto())))
                exec("UPDATE zbon SET end_time = TIMESTAMP '2026-03-05 00:00:00' WHERE zbon_nummer = 1")
                harness.clock.at("2026-03-04T22:00")
                harness.db.seed.fundFirstShop("1.00")
            },
            expected =
                "409 ZBON_PERIOD_OVERLAP: Z-report already exists for overlapping period: Z-Bon 1 ends at 2026-03-05T00:00, " +
                    "after the new period start 2026-03-03T22:00",
        ) { client -> harness.reply(harness.fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(countedAmount = "5.00"))) }

    @Test
    fun `Refused - the balance gate`() =
        assertRefused(
            seed = { seedDay(cashDay) },
            before = { client ->
                assertEquals("201", harness.reply(harness.fixture.closeWith(client, ZBonDto.CreateZBonRequestDto())))
                exec("UPDATE zbon SET closing_balance = closing_balance + 1 WHERE zbon_nummer = 1")
                harness.clock.at("2026-03-02T22:30")
                harness.db.seed.fundFirstShop("1.00")
            },
            expected = "400 VALIDATION_FAILED: Kassenbuch balance mismatch - last closing balance: 23.00, current kassenbuch balance: 22.00",
        ) { client -> harness.reply(harness.fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(countedAmount = "5.00"))) }

    @Test
    fun `Refused - payouts beyond the open tips`() =
        assertRefused(seed = { seedDay(tippedCashDay) }, expected = null) { client ->
            harness.reply(harness.fixture.closeWith(client, ZBonDto.CreateZBonRequestDto(tipPayouts = listOf(harness.cash("anna", "6.00")))))
        }

    @Test
    fun `Refused - a top-up source that does not exist`() =
        assertRefused(seed = { seedDay(tippedCashDay) }, expected = "404 RESOURCE_NOT_FOUND: Cash book with id=9999 not found") { client ->
            harness.reply(
                harness.fixture.closeWith(
                    client,
                    ZBonDto.CreateZBonRequestDto(
                        tipPayouts = listOf(harness.cash("anna", "5.00")),
                        topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = 9999, amount = "1.00"),
                    ),
                ),
            )
        }

    @Test
    fun `Refused - a top-up from the Ladenkasse itself`() =
        assertRefused(
            seed = { seedDay(tippedCashDay) },
            expected = "400 VALIDATION_FAILED: The top-up must come from another cash book than the Ladenkasse",
        ) { client ->
            val ladenkasse = scalar("SELECT id FROM cash_book WHERE is_fiscal = TRUE")!!.toLong()
            harness.reply(
                harness.fixture.closeWith(
                    client,
                    ZBonDto.CreateZBonRequestDto(
                        tipPayouts = listOf(harness.cash("anna", "5.00")),
                        topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = ladenkasse, amount = "1.00"),
                    ),
                ),
            )
        }

    /** Z10d's item-less session, with a count: the release completes the session in the bind; the forecast is unmoved. */
    @Test
    fun `the table release does not change the forecast`() =
        assertForecastBinds(
            seed = {
                seedDay(cashDay)
                harness.db.seed.tableWithSession("CEFEMPTY")
            },
            request = { ZBonDto.CreateZBonRequestDto(countedAmount = "23.00") },
            eigenbelege = 1,
        )

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────

    /**
     * Closes the day [seed] built with [request]: 201, one pre-check and one bind forecast, equal, whose [eigenbelege]
     * contents are exactly what was rendered and what the writers recorded, in booking order.
     */
    private fun assertForecastBinds(
        seed: ClosingForecastRig.() -> Unit,
        request: ClosingForecastRig.() -> ZBonDto.CreateZBonRequestDto,
        eigenbelege: Int,
    ) {
        harness.docRoot = docRoot
        harness.run(seed = seed) { client ->
            val response = harness.fixture.closeWith(client, harness.request())
            assertEquals("201", harness.reply(response))
            assertEquals(2, harness.forecasts.size, "one pre-check and one bind: no restart")
            val (precheck, bind) = harness.forecasts
            assertEquals(precheck, bind, "the bind re-derived the pre-check's forecast")
            val contents = harness.contentsOf(precheck)
            assertEquals(eigenbelege, contents.size, "in-closing Eigenbelege: $contents")
            assertEquals(contents, harness.docs.rendered, "rendered = forecast")
            assertEquals(contents, harness.docs.recorded, "recorded by the writers = forecast, in booking order")
            assertEquals(emptyList(), harness.docs.violations)
        }
    }

    /**
     * After [before], [closing] is refused with [expected] (or, null, with any refusal): every forecast it made is
     * `Refused`, nothing was rendered and no closing was written.
     */
    private fun assertRefused(
        seed: ClosingForecastRig.() -> Unit,
        before: suspend (HttpClient) -> Unit = {},
        expected: String?,
        closing: suspend (HttpClient) -> String,
    ) {
        harness.docRoot = docRoot
        harness.run(seed = seed) { client ->
            before(client)
            harness.forecasts.clear()
            val renders = harness.docs.renders.get()
            val zBons = count("zbon")
            val outcome = closing(client)
            if (expected != null) assertEquals(expected, outcome) else assertTrue(!outcome.startsWith("201"), outcome)
            assertTrue(harness.forecasts.isNotEmpty() && harness.forecasts.all { it == ClosingEigenbelegForecast.Refused }, "${harness.forecasts}")
            assertEquals(renders, harness.docs.renders.get(), "nothing rendered")
            assertEquals(zBons, count("zbon"), "no closing written")
        }
    }

    private fun exec(sql: String) = harness.db.execSql(sql)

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

    private suspend fun serviceClosing(
        employeeId: String,
        request: ZBonDto.CreateZBonRequestDto,
    ): Any =
        GlobalContext.get().get<ZBonService>().createReport(
            employeeId = employeeId,
            deviceId = DEVICE,
            countedAmount = request.countedAmount,
            tipPayouts = request.tipPayouts,
            heldCapabilities = Capability.entries.toSet(),
            topUp = request.topUp,
        )

    private suspend fun refusalOf(call: suspend () -> Any?): String =
        try {
            call()
            "returned"
        } catch (e: PosException) {
            "${e.httpStatus.value} ${e.code.name}: ${e.message}"
        }

    private companion object {
        const val DEVICE = "closing-forecast-device"
        const val UNKNOWN = "00000000-0000-0000-0000-00000000dead"
    }
}
