package org.example.project.features.zBon

import io.ktor.client.HttpClient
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
import org.example.project.testutils.seed.fiscal.count
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * T9-1: `createReport`'s balance gate must read the FISCAL book's last locked entry only.
 *
 * `currentBalance` runs per cash book, and a Tresor's own Kassensturz locks the Tresor's entries.
 * The gate used to take the highest-id locked entry across ALL books, so after a Tresor count it
 * compared the Tresor's balance with the Ladenkasse's closing balance and refused every Z-Bon with
 * "Kassenbuch balance mismatch" — a state only SQL could clear.
 *
 * Mutation caught: drop the `cashBookId inList fiscalCashBookIds()` predicate and the first test goes
 * RED with a 400 naming the Tresor balance. The second test keeps the guard honest: a real Ladenkasse
 * mismatch must still be refused.
 */
@DisplayName("Z-Bon createReport — the balance gate reads the fiscal book only (T9-1)")
@Tag("testdb")
class ZBonBalanceGateFiscalBookTest {
    @Test
    fun `a Z-Bon is not refused after a Tresor Kassensturz locked a later Tresor entry`() =
        testAppWithBooks(fiscalLockedBalance = CLOSING_BALANCE) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(
                HttpStatusCode.Created,
                response.status,
                "a Tresor's locked entry ($TRESOR_BALANCE) must not be compared with the Ladenkasse " +
                    "closing ($CLOSING_BALANCE): ${response.bodyAsText()}",
            )
            assertEquals(2, db.count("zbon").toInt(), "the new closing must be persisted")
        }

    @Test
    fun `a real Ladenkasse mismatch is still refused`() =
        testAppWithBooks(fiscalLockedBalance = BigDecimal("12.34")) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            assertTrue(
                response.bodyAsText().contains("Kassenbuch balance mismatch"),
                "the gate must still fire on the fiscal book: ${response.bodyAsText()}",
            )
            assertTrue(
                response.bodyAsText().contains("12.34"),
                "the gate must name the fiscal book's balance, not the Tresor's: ${response.bodyAsText()}",
            )
        }

    private companion object {
        val CLOSING_BALANCE: BigDecimal = BigDecimal("3.50")
        val TRESOR_BALANCE: BigDecimal = BigDecimal("49.50")
        val Z1_END = LocalDateTime(2026, 9, 25, 21, 0)
    }

    /**
     * Seeds, in id order: a LOCKED Ladenkasse entry (balance [fiscalLockedBalance]) swept by Z1
     * (closing [CLOSING_BALANCE]); then a LOCKED Tresor entry (balance [TRESOR_BALANCE]) as a
     * Kassensturz leaves it — the highest-id locked row; then an UNLOCKED Ladenkasse entry so the new
     * closing has business to sweep.
     */
    private fun testAppWithBooks(
        fiscalLockedBalance: BigDecimal,
        block: suspend (HttpClient, TestDbScope) -> Unit,
    ) = testDbApp(
        setupData = { db ->
            val seed = db.seed
            val now = currentTimeStamp()
            db.fiscalRows.terminal(clientId = "TERM-TEST", deviceId = "unknown", registeredAt = now)
            val admin = seed.adminOrNew().id
            val shop = seed.shop().shopId
            val ladenkasse = seed.fiscalBook(shop).id
            val tresor = seed.cashBook(shop, "Tresor", isFiscal = false, datevAccount = "1010").id

            // The H2 test assigned the swept entry to Z1 after writing it; Z1 is written first here so the entry
            // carries it from the start — the same rows, the entries still in the same id order.
            val z1 =
                db.fiscalRows.zBon(
                    shopId = shop,
                    employeeId = admin,
                    startTime = LocalDateTime(2026, 9, 25, 8, 0),
                    endTime = Z1_END,
                    createdAt = Z1_END,
                    zbonNummer = 1,
                    totalDiscounts = BigDecimal.ZERO,
                    adminTip = BigDecimal.ZERO,
                    cashRevenue = CLOSING_BALANCE,
                    closingBalance = CLOSING_BALANCE,
                    trainingRevenue = BigDecimal.ZERO,
                    trainingBillCount = 0,
                    refundAmount = BigDecimal.ZERO,
                    stornoBillCount = 0,
                )
            entry(db, shop, ladenkasse, admin, "2026-09-0001", BigDecimal("3.50"), fiscalLockedBalance, true, zBonId = z1)
            entry(db, shop, tresor, admin, "2026-09-0001", BigDecimal("49.50"), TRESOR_BALANCE, true)
            entry(db, shop, ladenkasse, admin, "2026-09-0002", BigDecimal("5.00"), fiscalLockedBalance + BigDecimal("5.00"), false)
        },
    ) { client, db -> block(client, db) }

    @Suppress("LongParameterList")
    private fun entry(
        db: TestDbScope,
        shop: Long,
        book: Long,
        admin: UUID,
        belegNr: String,
        amount: BigDecimal,
        balance: BigDecimal,
        locked: Boolean,
        zBonId: Long? = null,
    ): Long =
        db.fiscalRows.kassenbuchHeader(
            shopId = shop,
            cashBookId = book,
            employeeId = admin,
            entryType = KassenbuchEntryType.CASH_DEPOSIT,
            belegNr = belegNr,
            belegDatum = "25.09.2026",
            belegtext = "Einlage",
            waehrung = "EUR",
            totalAmount = amount,
            currentBalance = balance,
            createdAt = LocalDateTime(2026, 9, 25, 12, 0),
            isLocked = locked,
            zBonId = zBonId,
        )
}
