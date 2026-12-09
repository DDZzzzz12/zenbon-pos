package org.example.project.features.monthlyclose

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.example.project.core.domain.dto.monthlyclose.MonthlyCloseDto
import org.example.project.features.fiscalgolden.FiscalGoldenScenario
import org.example.project.features.fiscalgolden.GoldenNormalizer
import org.example.project.testutils.SourceRoots
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.zBonRow
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/**
 * The month close (`GET /api/v1/monthly-close`) on a real PostgreSQL:
 *
 * - the [FiscalGoldenScenario] day's March 2026 close against the H2 golden `monthlyclose/2026-03.json`
 *   (read only, never recorded; a difference is a finding and fails naming the first differing line);
 * - two closings with the same `start_time` whose heap order is not their id order: the Z-Bon roll-up lists
 *   them in id order (R6-Q2 (b): `ZBonRecordRepository.closedIn` orders by `start_time`, then id). Base's
 *   entity read had no tie-break and listed them in heap order (Z-Bon 2, then Z-Bon 1).
 *
 * On TestDb (step 5 S4d): both tests run on the fresh-install baseline in `testDbTest`; nothing here needs
 * `postgresTest`'s Exposed-built schema any more.
 */
@Tag("testdb")
@Timeout(value = 600, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@DisplayName("The month close on Postgres")
class MonthlyClosePostgresTest {
    @TempDir
    lateinit var docRoot: File

    @Test
    fun `the scenario's month close equals the H2 golden`() =
        FiscalGoldenScenario(docRoot).app { client, result ->
            val normalizer = GoldenNormalizer(docRoot.absolutePath, result.runDate)
            result.seed.manager(employeeNumber = "GOLD_MGR", username = "manager")
            val actual = normalizer.normalize(monthlyClose(client, "2026-03-01T00:00:00", "2026-04-01T00:00:00"))
            val golden = File(SourceRoots.repoRoot, "pos-server/src/test/resources/fiscal-golden/monthlyclose/2026-03.json").readText()
            if (golden != actual) {
                File(SourceRoots.repoRoot, "pos-server/build/fiscal-golden-postgres/monthlyclose/2026-03.json")
                    .apply { parentFile.mkdirs() }
                    .writeText(actual)
                val want = golden.split("\n")
                val got = actual.split("\n")
                val line = (0 until maxOf(want.size, got.size)).first { want.getOrNull(it) != got.getOrNull(it) }
                throw AssertionError(
                    "golden monthlyclose/2026-03.json differs on Postgres: first difference on line ${line + 1}:\n" +
                        "  expected: ${want.getOrNull(line) ?: "<end of file>"}\n  actual:   ${got.getOrNull(line) ?: "<end of file>"}",
                )
            }
        }

    @Test
    fun `two closings with the same start_time roll up in id order whatever the heap order`() {
        var ids = Pair(0L, 0L)
        testDbApp(setupData = { db -> ids = seedTie(db) }) { client, db ->
            val (first, second) = ids
            assertEquals(
                listOf(second, first),
                db.sql.longs("SELECT zbon_id FROM zbon ORDER BY ctid"),
                "precondition: Z-Bon 1's updated tuple sits behind Z-Bon 2's in the heap",
            )
            val dto =
                Json.decodeFromString<MonthlyCloseDto.MonthlyCloseResponseDto>(
                    monthlyClose(client, "2026-06-01T00:00:00", "2026-07-01T00:00:00"),
                )
            assertEquals(
                listOf(first, second),
                dto.zBonRollup.rows.map { it.zBonId },
                "on a start_time tie the roll-up lists the closings in id order (Z-Bon 1, then Z-Bon 2), not heap order",
            )
            assertEquals(
                listOf(MonthlyCloseDto.ZBonChainGapDto(afterZBonId = null, gapStart = "2026-06-01T00:00", gapEnd = "2026-06-10T00:00", hasBillsInGap = false)),
                dto.zBonRollup.chainGaps,
                "only the boundary gap before the tied start; no internal gap in either order",
            )
        }
    }

    /** Two closings over the same start; Z-Bon 1 (the lower id) is updated afterwards, so its tuple moves behind Z-Bon 2's. */
    private fun seedTie(db: TestDbScope): Pair<Long, Long> {
        val shop = db.seed.shop()
        val manager = db.seed.manager()
        val start = LocalDateTime(2026, 6, 10, 0, 0, 0)
        val first = db.seed.zBonRow(shop.shopId, manager.id, start, LocalDateTime(2026, 6, 10, 22, 0, 0), nummer = 1L)
        val second = db.seed.zBonRow(shop.shopId, manager.id, start, LocalDateTime(2026, 6, 11, 22, 0, 0), nummer = 2L)
        // A same-value update writes a new tuple, behind Z-Bon 2's.
        db.seed.rows.update("zbon", set = mapOf("zbon_nummer" to 1L), where = mapOf("zbon_id" to first))
        return first to second
    }

    private suspend fun monthlyClose(
        client: HttpClient,
        start: String,
        end: String,
    ): String {
        val token = TestAuthHelper.loginAs(client, "manager")
        val response =
            client.get("/api/v1/monthly-close?periodStart=$start&periodEnd=$end&comparePreviousPeriod=false&cadence=MANUAL") { bearerAuth(token) }
        val text = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, text)
        return pretty.encodeToString(JsonElement.serializer(), Json.parseToJsonElement(text))
    }

    private companion object {
        val pretty = Json { prettyPrint = true }
    }
}
