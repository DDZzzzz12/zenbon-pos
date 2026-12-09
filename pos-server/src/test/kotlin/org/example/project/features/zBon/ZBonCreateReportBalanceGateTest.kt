package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.adminOrNew
import org.example.project.testutils.seed.closing.headers
import org.example.project.testutils.seed.fiscal.count
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.HeaderSpec
import org.example.project.testutils.seed.zbon.headerRow
import org.example.project.testutils.seed.zbon.priorClosing
import org.example.project.testutils.seed.zbon.unknownDeviceTerminal
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `createReport`'s opening balance gate must read the **last** Kassenbuch entry of the previous
 * closing — including that closing's own aggregate entry, whose `created_at` lies on or after the
 * period boundary.
 *
 * The gate used to select `createdAt less report.startTime and isLocked` ordered by id. Both halves
 * are needed for the bug: `report.startTime` IS the previous Z-Bon's `endTime`
 * (`ZBonPeriods.startOf`), and the aggregate entry that carries the closing balance is
 * written *inside* that closing — phase 1 creates the entry, then stamps `endTime`, then phase 2
 * signs it on the TSE and `V78__release_fiscal_realignment` realigns `created_at` to that
 * TSE-attested signature time. The signature time is later than `endTime`, so the entry falls
 * outside a strict `less` and the gate read the *second-to-last* entry instead. The balances then
 * disagree by exactly the last period's movement and every future closing is refused with
 * "Kassenbuch balance mismatch" — a state the operator has no way to clear, since there is no
 * endpoint that edits a locked entry or a closing balance.
 *
 * `currentBalance` is a running balance carried forward in id order, so id order is the only
 * ordering that can be trusted to find "the balance as of the last closing".
 *
 * The mutation this guard catches (rule R13): restore the `createdAt less report.startTime`
 * predicate and this test goes RED with a 400 naming both balances.
 */
@DisplayName("Z-Bon createReport — the balance gate reads the previous closing's own aggregate entry")
@Tag("testdb")
class ZBonCreateReportBalanceGateTest {
    @Test
    fun `a closing is not refused when the previous aggregate entry is timestamped after the period end`() =
        testAppWithRealignedAggregateEntry { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            // Asserting the specific status and body: the whole defect was a deliberate 400 built on a
            // silently wrong row, so "not 500" or "a report exists" would both pass vacuously.
            assertEquals(
                HttpStatusCode.Created,
                response.status,
                "the gate must compare against the LAST locked entry ($AGGREGATE_BALANCE), " +
                    "not the one before it ($EARLIER_BALANCE): ${response.bodyAsText()}",
            )
            assertTrue(
                !response.bodyAsText().contains("Kassenbuch balance mismatch"),
                "the balance gate must not fire: ${response.bodyAsText()}",
            )

            run {
                assertEquals(
                    2,
                    db.count("zbon").toInt(),
                    "the new closing must be persisted alongside the seeded one",
                )
                assertTrue(
                    db.headers().all { it.isLocked },
                    "the closing must sweep the open entry it was created for",
                )
            }
        }

    // ---------------------------------------------------------------- fixtures

    private companion object {
        val Z1_START = LocalDateTime(2026, 7, 30, 8, 0)
        val EARLIER_CREATED = LocalDateTime(2026, 7, 30, 18, 0)
        val Z1_END = LocalDateTime(2026, 7, 30, 21, 50, 5)

        /**
         * Load-bearing: strictly AFTER [Z1_END], which is the next period's `startTime`. This models
         * the realigned TSE signature time of the aggregate entry — the phase-2 stamp that lands
         * after phase 1 has already closed the period.
         */
        val AGGREGATE_CREATED = LocalDateTime(2026, 7, 30, 21, 50, 9)

        val EARLIER_BALANCE: BigDecimal = BigDecimal("1054.36")
        val AGGREGATE_BALANCE: BigDecimal = BigDecimal("1497.56")
    }

    /**
     * Seeds a shop one closing deep, in the exact shape the production rows had:
     *  - `earlier`: a LOCKED entry of the previous period, created before `Z1.endTime`,
     *    `currentBalance` = [EARLIER_BALANCE] — the row the buggy gate picked;
     *  - `aggregate`: `Z1`'s own LOCKED aggregate entry, created **after** `Z1.endTime`,
     *    `currentBalance` = [AGGREGATE_BALANCE] — the row that actually carries the closing balance;
     *  - `Z1` with `closingBalance` = [AGGREGATE_BALANCE], so a correct gate finds them equal;
     *  - one UNLOCKED entry so there is open business for the new closing to sweep.
     *
     * Creation order is load-bearing: `earlier` is written first so `earlier.id < aggregate.id`,
     * which is what lets the id ordering and the `createdAt` window disagree.
     */
    private fun testAppWithRealignedAggregateEntry(block: suspend (io.ktor.client.HttpClient, TestDbScope) -> Unit) =
        testDbApp(
            setupData = { db ->
                db.unknownDeviceTerminal()

                val admin = db.seed.adminOrNew().id
                val shop = db.seed.shop().shopId
                val book = db.seed.fiscalBook(shop).id

                // Z1 is written first so its two entries carry it from the start (the H2 test assigned it after
                // writing them); the entries keep their id order.
                val z1 = db.priorClosing(shop, admin, Z1_START to Z1_END, nummer = 1, balance = AGGREGATE_BALANCE)

                // (1) lower id, inside the previous period's time window.
                db.headerRow(
                    shop,
                    book,
                    admin,
                    HeaderSpec(
                        belegNr = "2026-07-0073",
                        belegDatum = "30.07.2026",
                        belegtext = "Lieferando",
                        totalAmount = BigDecimal("449.00"),
                        currentBalance = EARLIER_BALANCE,
                        createdAt = EARLIER_CREATED,
                        isLocked = true,
                        zBonId = z1,
                    ),
                )

                // (2) higher id, but timestamped AFTER the period end — the realigned aggregate.
                db.headerRow(
                    shop,
                    book,
                    admin,
                    HeaderSpec(
                        belegNr = "2026-07-0074",
                        belegDatum = "30.07.2026",
                        belegtext = "ZBon Nr. 1",
                        totalAmount = BigDecimal("443.20"),
                        currentBalance = AGGREGATE_BALANCE,
                        createdAt = AGGREGATE_CREATED,
                        entryType = KassenbuchEntryType.CASH_SALE,
                        isLocked = true,
                        isZbonAggregate = true,
                        zBonId = z1,
                    ),
                )

                // (3) the open business the new closing is taken for.
                db.headerRow(
                    shop,
                    book,
                    admin,
                    HeaderSpec(
                        belegNr = "2026-07-0075",
                        belegDatum = "31.07.2026",
                        belegtext = "Privateinlage",
                        totalAmount = BigDecimal("846.10"),
                        currentBalance = BigDecimal("2343.66"),
                        createdAt = LocalDateTime(2026, 7, 31, 18, 0),
                    ),
                )
            },
        ) { client, db -> block(client, db) }
}
