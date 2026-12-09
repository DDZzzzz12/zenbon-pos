package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.adminOrNew
import org.example.project.testutils.seed.closing.headers
import org.example.project.testutils.seed.firstShopOrNull
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.HeaderSpec
import org.example.project.testutils.seed.zbon.cashBookById
import org.example.project.testutils.seed.zbon.headerRow
import org.example.project.testutils.seed.zbon.unknownDeviceTerminal
import org.example.project.testutils.seed.zbon.zBons
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Task 2 of the Z-Bon auto-transfer plan (2026-08-08).
 *
 * A `CASH_TRANSFER_OUT` (Geldtransit) totalAmount is negative, so the naive sign-based split in
 * `ZBonServiceImpl.createReport` used to fold it into `expenses`. Under DSFinV-K a Geldtransit is
 * its own GV_TYP, distinct from `Auszahlung` — it must not be reported as an expense.
 *
 * The subtlety this test exists to pin down: `closingBalance` must NOT change. The cash genuinely
 * left the drawer (to the Tresor), so the balance must still fall by the transfer amount — only the
 * *reported* `expenses` figure excludes it. A "fix" that drops the transfer from both `expenses` and
 * `closingBalance` would make the Z-Bon claim the money never left, which is worse than the bug.
 */
@DisplayName("Z-Bon closing separates a Geldtransit from expenses")
@Tag("testdb")
class ZBonAutoTransferTest {
    private companion object {
        /** The Tresor's starting balance in the Task 4 fixtures — proves "unchanged" means something. */
        val TRESOR_OPENING_BALANCE: BigDecimal = BigDecimal("300.00")
    }

    @Test
    fun `a Geldtransit does not count as an expense but does reduce the closing balance`() =
        testAppWithFiscalGeldtransit { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(
                HttpStatusCode.Created,
                response.status,
                "expected the closing to succeed: ${response.bodyAsText()}",
            )

            run {
                val report = db.seed.zBons().first()

                // NOT -230.00 — if the transfer were still folded into expenses (the pre-fix
                // behaviour), this would be -30.00 + -200.00 = -230.00.
                assertEquals(
                    0,
                    BigDecimal("-30.00").compareTo(report.expenses),
                    "the Geldtransit must not be counted as an expense, got ${report.expenses}",
                )
                assertEquals(
                    0,
                    BigDecimal("500.00").compareTo(report.cashRevenue),
                    "cashRevenue must only hold the genuine deposit, got ${report.cashRevenue}",
                )
                // The important half: opening(0) + revenues(500) + expenses(-30) + transfer(-200) =
                // 270.00. A fix that merely excludes the transfer from expenses without still
                // applying it here would leave this at 470.00 — claiming the cash never left.
                assertEquals(
                    0,
                    BigDecimal("270.00").compareTo(report.closingBalance),
                    "closingBalance must still fall by the transfer amount — the cash really left " +
                        "the drawer, got ${report.closingBalance}",
                )
            }
        }

    /**
     * Task 4 of the same plan.
     *
     * A Tresor exists, but `CASH_BOOK_TRANSFER_TARGET` is never set in this fixture — the feature
     * must stay inert, exactly as it behaved before Task 4 landed.
     */
    @Test
    fun `no target configured means no transfer — today's behaviour is unchanged`() =
        testAppWithTransferScenario(revenue = BigDecimal("400.00"), configureTransferTarget = false) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(
                HttpStatusCode.Created,
                response.status,
                "expected the closing to succeed: ${response.bodyAsText()}",
            )

            run {
                val headers = db.headers()
                assertTrue(
                    headers.none { it.transferId != null },
                    "no header may carry a transferId when no transfer target is configured",
                )

                val tresorEntries = headers.filter { db.seed.cashBookById(it.cashBookId).name == "Tresor" }
                assertEquals(
                    1,
                    tresorEntries.size,
                    "no leg should land in the Tresor when the auto-transfer feature is off",
                )
                assertEquals(
                    0,
                    TRESOR_OPENING_BALANCE.compareTo(tresorEntries.single().currentBalance),
                    "the Tresor balance must be unchanged when no transfer runs",
                )
            }
        }

    /**
     * The ordering guard this whole task exists for: the Ladenkasse leg must be locked by THIS
     * closing's own sweep (created before it runs), and the Tresor leg must stay unlocked (a Tresor
     * is swept by its own Kassensturz, never by a register closing).
     */
    @Test
    fun `with a target configured the closing books both legs`() =
        testAppWithTransferScenario(revenue = BigDecimal("800.00"), configureTransferTarget = true) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(
                HttpStatusCode.Created,
                response.status,
                "expected the closing to succeed: ${response.bodyAsText()}",
            )

            run {
                val transferLegs = db.headers().filter { it.transferId != null }
                assertEquals(2, transferLegs.size, "a transfer books exactly two legs")
                assertEquals(
                    1,
                    transferLegs.map { it.transferId }.distinct().size,
                    "both legs must share ONE transferId",
                )

                val outLeg = transferLegs.single { it.entryType == KassenbuchEntryType.CASH_TRANSFER_OUT }
                val inLeg = transferLegs.single { it.entryType == KassenbuchEntryType.CASH_TRANSFER_IN }

                assertTrue(db.seed.cashBookById(outLeg.cashBookId).isFiscal, "the OUT leg must sit on the fiscal Ladenkasse")
                assertEquals(
                    0,
                    BigDecimal("-800.00").compareTo(outLeg.totalAmount),
                    "the Ladenkasse leg must be negative, got ${outLeg.totalAmount}",
                )
                // The assertion that matters: THIS closing's sweep must have locked it. A leg
                // created after the sweep would be stranded is_locked=false forever, with no
                // unlock/delete/repair path (see the ordering comment in ZBonServiceImpl.createReport).
                assertTrue(
                    outLeg.isLocked,
                    "the fiscal leg must be locked by THIS closing's sweep",
                )

                assertFalse(db.seed.cashBookById(inLeg.cashBookId).isFiscal, "the IN leg must sit on the non-fiscal Tresor")
                assertEquals(
                    0,
                    BigDecimal("800.00").compareTo(inLeg.totalAmount),
                    "the Tresor leg must be positive, got ${inLeg.totalAmount}",
                )
                assertEquals("Tageseinnahmen", inLeg.belegtext)
                assertEquals(TseSigningStatus.NOT_APPLICABLE, inLeg.tseSigningStatus)
                // The other half of the assertion that matters: a Tresor entry is never swept by a
                // register closing — it stays open for its own Kassensturz.
                assertFalse(inLeg.isLocked, "a Tresor entry must never be locked by a register closing")

                val outDocId = outLeg.linkedDocumentId
                val inDocId = inLeg.linkedDocumentId
                assertNotNull(outDocId, "the Ladenkasse leg must carry a linked document")
                assertNotNull(inDocId, "the Tresor leg must carry a linked document")
                assertNotEquals(
                    outDocId,
                    inDocId,
                    "linkedDocumentId is uniqueIndex — the two legs cannot share one document",
                )
            }
        }

    /**
     * A distinct (non-round) revenue figure from the other two tests, so this cannot pass by
     * coincidentally matching a hardcoded literal shared with them.
     */
    @Test
    fun `the transfer amount is the Z-Bon's cash revenue`() =
        testAppWithTransferScenario(revenue = BigDecimal("356.78"), configureTransferTarget = true) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(
                HttpStatusCode.Created,
                response.status,
                "expected the closing to succeed: ${response.bodyAsText()}",
            )

            run {
                val report = db.seed.zBons().first()
                assertEquals(
                    0,
                    BigDecimal("356.78").compareTo(report.cashRevenue),
                    "fixture guard: report.cashRevenue must reflect the seeded takings, got ${report.cashRevenue}",
                )

                val outLeg = db.headers().single { it.entryType == KassenbuchEntryType.CASH_TRANSFER_OUT }
                val inLeg = db.headers().single { it.entryType == KassenbuchEntryType.CASH_TRANSFER_IN }

                assertEquals(
                    0,
                    report.cashRevenue.compareTo(outLeg.totalAmount.negate()),
                    "the Ladenkasse leg's magnitude must equal report.cashRevenue exactly",
                )
                assertEquals(
                    0,
                    report.cashRevenue.compareTo(inLeg.totalAmount),
                    "the Tresor leg's amount must equal report.cashRevenue exactly",
                )
            }
        }

    /**
     * The fiscal leg of the closing's Geldtransit is a Ladenkasse entry like any other, so the
     * closing must sign it — or queue it — the way `createTransfer` signs a manual Geldtransit.
     * `createTransferLegsInTransaction` marks the leg PENDING and leaves signing to its caller; the
     * closing never did it, so the leg sat PENDING with no TSE transaction and no queue row, and
     * `TsePendingSweeper` (bills only) never rescued it. Found on the 2026-09-11 upgrade rehearsal.
     *
     * The closing's own CASH_SALE aggregate is not signed at all since spec 2026-10-09 (it restates
     * sales each bill already signed): it must record NOT_APPLICABLE and carry no TSE transaction.
     */
    @Test
    fun `the closing signs its Ladenkasse leg and leaves its aggregate unsigned`() =
        testAppWithTransferScenario(revenue = BigDecimal("640.00"), configureTransferTarget = true) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(
                HttpStatusCode.Created,
                response.status,
                "expected the closing to succeed: ${response.bodyAsText()}",
            )

            run {
                val aggregate = db.headers().single { it.isZbonAggregate }
                val outLeg = db.headers().single { it.entryType == KassenbuchEntryType.CASH_TRANSFER_OUT }

                assertEquals(
                    TseSigningStatus.NOT_APPLICABLE,
                    aggregate.tseSigningStatus,
                    "the aggregate restates already-signed sales: no TSE transaction (spec 2026-10-09)",
                )
                assertNull(aggregate.tseTransactionId, "the aggregate carries no TSE transaction")
                assertNotEquals(
                    TseSigningStatus.PENDING,
                    outLeg.tseSigningStatus,
                    "the Ladenkasse leg must be signed or queued by the closing, not stranded PENDING",
                )
            }
        }

    // ---------------------------------------------------------------- fixture

    private fun testAppWithFiscalGeldtransit(block: suspend (io.ktor.client.HttpClient, TestDbScope) -> Unit) =
        testDbApp(
            setupData = { db ->
                db.unknownDeviceTerminal()
                val admin = db.seed.adminOrNew().id
                val shop = (db.seed.firstShopOrNull() ?: db.seed.shop()).shopId

                val kasse = db.seed.fiscalBook(shop).id
                val tresor = db.seed.cashBook(shop, "Tresor", isFiscal = false, datevAccount = "1010").id

                // A genuine positive: a deposit into the till.
                db.headerRow(shop, kasse, admin, HeaderSpec("2026-07-0001", "19.07.2026", "Einlage Ladenkasse", BigDecimal("500.00"), BigDecimal("500.00")))
                // A genuine expense — this one MUST still land in `expenses`.
                db.headerRow(
                    shop,
                    kasse,
                    admin,
                    HeaderSpec(
                        "2026-07-0002",
                        "19.07.2026",
                        "Buerobedarf",
                        BigDecimal("-30.00"),
                        BigDecimal("470.00"),
                        entryType = KassenbuchEntryType.CASH_EXPENSE,
                    ),
                )
                // The Geldtransit under test: booked on the FISCAL book (the sweep only
                // collects fiscal entries), moving cash out to the Tresor.
                db.headerRow(
                    shop,
                    kasse,
                    admin,
                    HeaderSpec(
                        "2026-07-0003",
                        "19.07.2026",
                        "Geldtransit Tresor",
                        BigDecimal("-200.00"),
                        BigDecimal("270.00"),
                        entryType = KassenbuchEntryType.CASH_TRANSFER_OUT,
                        counterpartyBookId = tresor,
                    ),
                )
            },
        ) { client, db -> block(client, db) }

    /**
     * A fiscal Ladenkasse with [revenue] of unswept takings, and a Tresor with
     * [TRESOR_OPENING_BALANCE] already in it (so a "the Tresor balance is unchanged" assertion
     * proves something). When [configureTransferTarget] is true, `CASH_BOOK_TRANSFER_TARGET` is set
     * to the Tresor's id.
     *
     * `ShopConfigurationManager.refreshConfiguration()` runs unconditionally, even when
     * [configureTransferTarget] is false: it is a process-wide singleton with a 30-minute cache, so
     * without forcing a reload a prior test's cached settings (in either state) could leak into this
     * one depending on JUnit's execution order.
     */
    private fun testAppWithTransferScenario(
        revenue: BigDecimal,
        configureTransferTarget: Boolean,
        block: suspend (io.ktor.client.HttpClient, TestDbScope) -> Unit,
    ) = testDbApp(
        setupData = { db ->
            db.unknownDeviceTerminal()
            val admin = db.seed.adminOrNew().id
            val shop = (db.seed.firstShopOrNull() ?: db.seed.shop()).shopId

            val kasse = db.seed.fiscalBook(shop).id
            val tresor = db.seed.cashBook(shop, "Tresor", isFiscal = false, datevAccount = "1010").id

            // The Tresor's own opening balance — untouched by the closing in every scenario
            // except when a transfer lands the Tageseinnahmen leg on top of it.
            db.headerRow(shop, tresor, admin, HeaderSpec("2026-07-8001", "19.07.2026", "Tresor Anfangsbestand", TRESOR_OPENING_BALANCE, TRESOR_OPENING_BALANCE))

            // The day's takings on the Ladenkasse — unswept, so the closing's own aggregate +
            // this row are the only contributors to report.cashRevenue.
            db.headerRow(shop, kasse, admin, HeaderSpec("2026-07-8002", "19.07.2026", "Tageseinnahmen", revenue, revenue))

            if (configureTransferTarget) {
                // The H2 test upserted the configuration row raw; it goes through the configuration repository here.
                db.seed.setting(shop, ConfigKey.CASH_BOOK_TRANSFER_TARGET, JsonPrimitive(tresor.toString()), "test")
            }
            runBlocking { ShopConfigurationManager.refreshConfiguration() }
        },
    ) { client, db -> block(client, db) }
}
