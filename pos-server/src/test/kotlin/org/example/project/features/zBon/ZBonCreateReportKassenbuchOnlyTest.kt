package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.features.zBon.domain.CashScope
import org.example.project.features.zBon.domain.OpenBusinessCheck
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.adminOrNew
import org.example.project.testutils.seed.closing.headers
import org.example.project.testutils.seed.firstShopOrNull
import org.example.project.testutils.seed.fiscal.count
import org.example.project.testutils.seed.openBusinessCheck
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.HeaderSpec
import org.example.project.testutils.seed.zbon.headerRow
import org.example.project.testutils.seed.zbon.unknownDeviceTerminal
import org.example.project.testutils.seed.zbon.zBons
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Round-7 C9, the **other** polarity of [org.example.project.features.zBon.domain.OpenBusinessCheck].
 *
 * Widening the predicate to cover Kassenbuch entries is only half a fix. `createReport` gated twice
 * on bills: once through `OpenBusinessCheck` and again on `allBills.isEmpty()`. Widening only the
 * first would **deadlock the operator**: a booked Privateinlage blocks the fiscal shop edit
 * (Tz. 3.2 closing duty) while the closing that would clear it is refused for "no bills".
 *
 * So a Kassenabschluss over a day with Kassenbuch movement but no sales must succeed, and both
 * gates must agree on what "nothing to close" means.
 *
 * The deadlock has a **second level**, which the first version of this fix moved rather than
 * removed and a reviewer caught: `ZBonPeriods.startOf` derives the period start from
 * the first `TableSession` when no closing exists yet. `BillTable.tableSession` is a non-nullable
 * reference, so before the widening "open business" implied a bill implied a session and that
 * throw was structurally unreachable. Kassenbuch has no `TableSession` coupling at all, so a
 * Kassenbuch-only shop reached it — and it was a bare `Exception`, i.e. a 500 on the very endpoint
 * the 409 tells the operator to call. Hence `a Kassenbuch-only shop with NO TableSession …` below.
 */
@DisplayName("Z-Bon createReport — a Kassenbuch-only day is closable (C9)")
@Tag("testdb")
class ZBonCreateReportKassenbuchOnlyTest {
    @Test
    fun `a day with a Kassenbuch entry but no bills can be closed`() =
        testAppWithKbOnlyDay { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(
                HttpStatusCode.Created,
                response.status,
                "a booked Kassenbuch Vorgang is business that must be closable: ${response.bodyAsText()}",
            )

            run {
                val report = db.seed.zBons().first()
                val headers = db.headers()
                assertTrue(
                    headers.all { it.isLocked },
                    "the closing must sweep and lock the Kassenbuch entry it was created for",
                )
                assertEquals(
                    report.id,
                    headers.first { !it.isZbonAggregate }.zBonId,
                    "the entry must be assigned to the closing that swept it",
                )
            }
        }

    /**
     * The deadlock's second level. A shop that has only ever booked Kassenbuch movement — no
     * table, no session, no bill — must still be able to take the Kassenabschluss that its own
     * 409 `SHOP_INFO_CLOSING_REQUIRED` demands. Pre-fix this hit a bare `Exception("No session
     * found")`, which `StatusPages` maps through its `Throwable` handler to a 500 with no
     * actionable message, leaving the operator with no way out short of ringing up a real sale.
     */
    @Test
    fun `a Kassenbuch-only shop with NO TableSession can still close and then edit its Stammdaten`() =
        testAppWithKbOnlyDayAndNoSession { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertTrue(
                response.status.value < 500,
                "the endpoint the 409 points the operator to must never answer 5xx: " +
                    "${response.status} ${response.bodyAsText()}",
            )
            assertEquals(
                HttpStatusCode.Created,
                response.status,
                "a Kassenbuch-only shop has business to close: ${response.bodyAsText()}",
            )

            // The whole point of clearing it: the Tz. 3.2 closing duty must now be satisfied.
            run {
                assertTrue(
                    db.headers().all { it.isLocked },
                    "the closing must sweep the entry that was blocking the shop edit",
                )
                val check: OpenBusinessCheck = db.seed.openBusinessCheck()
                assertFalse(
                    db.seed.read { check.hasOpenBusiness(CashScope.ALL_BOOKS) },
                    "after the closing the fiscal shop edit must be possible again",
                )
            }
        }

    @Test
    fun `a day with nothing open at all is still refused`() =
        testAppWithEmptyDay { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            // Asserting the SPECIFIC status on purpose: `!= Created` plus a zero row count both pass
            // vacuously on a 500, because zbonNummer is computed in-transaction and a crash rolls the
            // row back — exactly how the no-session 500 above hid in this suite.
            assertEquals(
                HttpStatusCode.BadRequest,
                response.status,
                "an empty day must be refused deliberately, not by crashing: ${response.bodyAsText()}",
            )
            assertTrue(
                response.bodyAsText().contains("ZBON_NOTHING_TO_CLOSE"),
                "the refusal must be the OpenBusinessCheck gate, with its own code: ${response.bodyAsText()}",
            )
            assertEquals(0L, db.count("zbon"))
        }

    // ---------------------------------------------------------------- fixtures

    /** The open Privateinlage of 100.00 in the first shop's fiscal book that makes a Kassenbuch-only day. */
    private fun privateinlage(db: TestDbScope) {
        val admin = db.seed.adminOrNew().id
        val shop = db.seed.shop().shopId
        db.headerRow(
            shop,
            db.seed.fiscalBook(shop).id,
            admin,
            HeaderSpec(
                belegNr = "2026-07-0001",
                belegDatum = "19.07.2026",
                belegtext = "Privateinlage",
                totalAmount = BigDecimal("100.00"),
                currentBalance = BigDecimal("100.00"),
                createdAt = currentTimeStamp(),
            ),
        )
    }

    private fun testAppWithKbOnlyDay(block: suspend (io.ktor.client.HttpClient, TestDbScope) -> Unit) =
        testDbApp(
            setupData = { db ->
                // A shop that has traded before: `ZBonPeriods.startOf` derives the period start
                // from the first TableSession when no previous closing exists. Closed and freed, so
                // it is not itself open business.
                val tws = db.seed.tableWithSession("KB1")

                // Terminal for the token's deviceId (no X-Device-ID header at login => "unknown")
                db.unknownDeviceTerminal()
                db.seed.completeAndFree(tws)
                privateinlage(db)
            },
        ) { client, db -> block(client, db) }

    /**
     * A shop that has NEVER opened a table: zero `TableSession` rows, one unlocked Kassenbuch
     * entry. Deliberately does not call `tableWithSession` — seeding one would recreate the
     * coupling this test exists to prove is gone.
     */
    private fun testAppWithKbOnlyDayAndNoSession(block: suspend (io.ktor.client.HttpClient, TestDbScope) -> Unit) =
        testDbApp(
            setupData = { db ->
                db.unknownDeviceTerminal()
                privateinlage(db)
            },
        ) { client, db -> block(client, db) }

    private fun testAppWithEmptyDay(block: suspend (io.ktor.client.HttpClient, TestDbScope) -> Unit) =
        testDbApp(
            setupData = { db ->
                db.seed.adminOrNew()
                if (db.seed.firstShopOrNull() == null) db.seed.shop()
            },
        ) { client, db -> block(client, db) }
}
