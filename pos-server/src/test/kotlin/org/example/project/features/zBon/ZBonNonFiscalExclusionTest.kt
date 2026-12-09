package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.adminOrNew
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.headers
import org.example.project.testutils.seed.firstShopOrNull
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.cashBookById
import org.example.project.testutils.seed.zbon.zBons
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@DisplayName("Z-Bon closing ignores non-fiscal cash books")
@Tag("testdb")
class ZBonNonFiscalExclusionTest {
    private companion object {
        const val TRESOR_BELEG = "2026-07-9001"
    }

    @Test
    fun `the closing excludes Tresor cash and leaves its entries unlocked`() =
        testAppWithKasseAndTresor { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(
                HttpStatusCode.Created,
                response.status,
                "the post-condition must not trip on the unlocked Tresor entry: ${response.bodyAsText()}",
            )

            run {
                val report = db.seed.zBons().first()

                // 100.00 from the Ladenkasse only — the 500.00 in the safe is not till cash and
                // must not appear in the Kassenbestand reported through DSFinV-K.
                assertEquals(
                    0,
                    BigDecimal("100.00").compareTo(report.cashRevenue),
                    "cashRevenue must exclude the Tresor deposit, got ${report.cashRevenue}",
                )

                val headers = db.headers()
                val tresorEntry = headers.first { it.belegNr == TRESOR_BELEG }
                assertFalse(tresorEntry.isLocked, "a register closing must not close the safe book")
                assertNull(tresorEntry.zBonId, "a Tresor entry belongs to no Z-Bon")

                val fiscalEntries = headers.filter { db.seed.cashBookById(it.cashBookId).isFiscal }
                assertTrue(
                    fiscalEntries.all { it.isLocked },
                    "every fiscal entry must still be swept and locked",
                )
            }
        }

    @Test
    fun `the Z-Bon aggregate entry lands in the fiscal book`() =
        testAppWithKasseAndTresor { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            client.post("/api/z-bon") { bearerAuth(token) }

            run {
                val aggregate = db.headers().first { it.isZbonAggregate }
                assertTrue(
                    db.seed.cashBookById(aggregate.cashBookId).isFiscal,
                    "the closing's own aggregate entry is register turnover, not safe cash",
                )
            }
        }

    // ---------------------------------------------------------------- fixture

    private fun testAppWithKasseAndTresor(block: suspend (io.ktor.client.HttpClient, TestDbScope) -> Unit) =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val now = currentTimeStamp()
                db.fiscalRows.terminal(clientId = "TERM-TEST", deviceId = "unknown", registeredAt = now)
                val admin = seed.adminOrNew()
                val shop = seed.firstShopOrNull() ?: seed.shop()

                val kasse = seed.fiscalBook(shop.shopId)
                val tresor = seed.cashBook(shop.shopId, "Tresor", isFiscal = false, datevAccount = "1010")

                db.fiscalRows.kassenbuchHeader(
                    shopId = shop.shopId,
                    employeeId = admin.id,
                    cashBookId = kasse.id,
                    entryType = KassenbuchEntryType.CASH_DEPOSIT,
                    belegNr = "2026-07-0001",
                    belegDatum = "19.07.2026",
                    belegtext = "Einlage Ladenkasse",
                    waehrung = "EUR",
                    totalAmount = BigDecimal("100.00"),
                    currentBalance = BigDecimal("100.00"),
                    createdAt = now,
                )
                db.fiscalRows.kassenbuchHeader(
                    shopId = shop.shopId,
                    employeeId = admin.id,
                    cashBookId = tresor.id,
                    entryType = KassenbuchEntryType.CASH_DEPOSIT,
                    belegNr = TRESOR_BELEG,
                    belegDatum = "19.07.2026",
                    belegtext = "Einlage Tresor",
                    waehrung = "EUR",
                    totalAmount = BigDecimal("500.00"),
                    currentBalance = BigDecimal("500.00"),
                    createdAt = now,
                )
            },
        ) { client, db -> block(client, db) }
}
