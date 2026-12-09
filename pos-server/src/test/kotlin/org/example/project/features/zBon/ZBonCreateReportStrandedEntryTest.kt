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
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.headers
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Round-7 D9 — a *stranded* unlocked Kassenbuch entry must be **healed** by the next closing, not
 * turned into a permanent brick.
 *
 * The closing sweep locks entries by an id window (`id greater lastLockedEntry.id`) while its
 * post-condition counts unlocked entries **globally** (`isLocked eq false`). The two scopes
 * disagree: an unlocked entry whose id sits *below* the watermark is never re-swept yet is always
 * counted, so `createReport` throws "Some kassenbuch entries are not locked" on **every** future
 * closing — permanently, with no repair path (there is exactly one `isLocked = true` writer, KB has
 * no delete/unlock endpoint). The same stranded row also keeps `OpenBusinessCheck` true forever, so
 * every fiscal `updateShopInfo` 409s. The whole shop is wedged.
 *
 * Such a row is produced by the createSignedEntry-vs-createReport `REPEATABLE_READ` race (an entry
 * committed after the closing pinned its snapshot has a low id but is invisible to that closing).
 * This test reproduces the resulting **state** directly (deterministic, no race needed): a prior
 * closing `Z1` with a locked anchor entry of a *higher* id, and an unlocked entry of a *lower* id
 * that no closing ever swept.
 *
 * The mutation this guard catches (rule R13): revert the sweep predicate to `id greater watermark`
 * and this test goes RED — `createReport` answers 400 and the stranded entry stays unlocked.
 */
@DisplayName("Z-Bon createReport — a stranded unlocked Kassenbuch entry is healed, not a permanent brick (R7-D9)")
@Tag("testdb")
class ZBonCreateReportStrandedEntryTest {
    @Test
    fun `a stranded unlocked entry below the watermark is swept and locked by the next closing`() =
        testAppWithStrandedEntry { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(
                HttpStatusCode.Created,
                response.status,
                "a closing must HEAL a stranded unlocked entry, not answer 400 forever: " +
                    response.bodyAsText(),
            )

            run {
                val headers = db.headers()
                assertTrue(
                    headers.all { it.isLocked },
                    "the closing must leave no unlocked entry behind — the stranded row included",
                )
                val stranded = headers.first { it.belegtext == STRANDED_TEXT }
                assertTrue(stranded.isLocked, "the previously-stranded entry is now locked")
                assertNotNull(
                    stranded.zBonId,
                    "the previously-stranded entry is assigned to the closing that healed it",
                )
            }
        }

    // ---------------------------------------------------------------- fixtures

    private companion object {
        const val STRANDED_TEXT = "STRANDED-PRIVATEINLAGE"

        val Z1_START = LocalDateTime(2026, 7, 18, 8, 0)
        val ANCHOR_CREATED = LocalDateTime(2026, 7, 18, 9, 0)
        val Z1_END = LocalDateTime(2026, 7, 18, 20, 0)
    }

    /**
     * Seeds the exact post-race state:
     *  - a prior closing `Z1` (zbonNummer 1, closingBalance 100.00),
     *  - `anchor`: a LOCKED entry assigned to `Z1`, created before `Z1.endTime` — it is the
     *    watermark the next closing computes (`lastKassenEntry` = highest-id locked entry before
     *    the period start = `Z1.endTime`),
     *  - `stranded`: an UNLOCKED entry created FIRST so its id is *below* `anchor`'s, with `zBon`
     *    null — the entry no closing ever swept.
     *
     * Creation order is load-bearing: `stranded` is written before `anchor`, so
     * `stranded.id < anchor.id < watermark`, which is precisely what makes the id-bounded sweep
     * skip it while the global post-condition counts it.
     */
    private fun testAppWithStrandedEntry(block: suspend (io.ktor.client.HttpClient, TestDbScope) -> Unit) =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val now = currentTimeStamp()

                db.fiscalRows.terminal(clientId = "TERM-TEST", deviceId = "unknown", registeredAt = now)

                val admin = seed.adminOrNew().id
                val shop = seed.shop().shopId
                val book = seed.fiscalBook(shop).id

                // Z1 is written first so the anchor carries it from the start (the H2 test assigned it after
                // writing the anchor); the two entries keep their id order.
                val z1 =
                    db.fiscalRows.zBon(
                        shopId = shop,
                        employeeId = admin,
                        startTime = Z1_START,
                        endTime = Z1_END,
                        createdAt = Z1_END,
                        zbonNummer = 1,
                        totalDiscounts = BigDecimal.ZERO,
                        adminTip = BigDecimal.ZERO,
                        cashRevenue = BigDecimal("100.00"),
                        closingBalance = BigDecimal("100.00"),
                        trainingRevenue = BigDecimal.ZERO,
                        trainingBillCount = 0,
                        refundAmount = BigDecimal.ZERO,
                        stornoBillCount = 0,
                    )

                // (1) stranded FIRST => lowest id, unlocked, never in a closing.
                db.fiscalRows.kassenbuchHeader(
                    shopId = shop,
                    cashBookId = book,
                    employeeId = admin,
                    entryType = KassenbuchEntryType.CASH_DEPOSIT,
                    belegNr = "2026-07-0002",
                    belegDatum = "19.07.2026",
                    belegtext = STRANDED_TEXT,
                    waehrung = "EUR",
                    totalAmount = BigDecimal("50.00"),
                    currentBalance = BigDecimal("150.00"),
                    createdAt = now,
                )

                // (2) anchor SECOND => higher id, locked, belongs to Z1, before Z1.endTime.
                db.fiscalRows.kassenbuchHeader(
                    shopId = shop,
                    cashBookId = book,
                    employeeId = admin,
                    entryType = KassenbuchEntryType.CASH_DEPOSIT,
                    belegNr = "2026-07-0001",
                    belegDatum = "18.07.2026",
                    belegtext = "ANCHOR",
                    waehrung = "EUR",
                    totalAmount = BigDecimal("100.00"),
                    currentBalance = BigDecimal("100.00"),
                    createdAt = ANCHOR_CREATED,
                    isLocked = true,
                    zBonId = z1,
                )
            },
        ) { client, db -> block(client, db) }
}
