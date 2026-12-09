package org.example.project.features.zBon

import io.ktor.client.HttpClient
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.cardTerminal.CardTerminalDto
import org.example.project.core.domain.dto.document.DocumentSummaryDto
import org.example.project.core.domain.dto.product.FavouriteProductDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.core.error.PosErrorCode
import org.example.project.db.DatabaseEngine
import org.example.project.db.LockKey
import org.example.project.db.WriteLock
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.audit.domain.models.NewTransactionAudit
import org.example.project.features.audit.domain.repository.AuditWriteRepository
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.cardTerminal.data.service.CardTerminalServiceImpl
import org.example.project.features.cardTerminal.domain.service.CardTerminalService
import org.example.project.features.cardTerminal.zvt.client.ZvtClient
import org.example.project.features.cardTerminal.zvt.client.ZvtMessageHandler
import org.example.project.features.cardTerminal.zvt.models.ZvtTransactionResult
import org.example.project.features.document.data.service.KassenbuchDocumentsImpl
import org.example.project.features.fiscalgolden.DeviceCacheState
import org.example.project.features.fiscalgolden.Fault
import org.example.project.features.fiscalgolden.FaultingTseDevice
import org.example.project.features.fiscalgolden.GoldenClock
import org.example.project.features.fiscalgolden.RecordingTseDevice
import org.example.project.features.fiscalgolden.recordingTseAdmin
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchEntry
import org.example.project.features.kassenbuch.domain.models.RenderedDocument
import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.product.data.service.FavouriteProductServiceImpl
import org.example.project.features.product.domain.service.FavouriteProductService
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.tse.data.service.PendingSweepSources
import org.example.project.features.tse.data.service.TsePendingSweeper
import org.example.project.features.tse.data.service.TseSigningRetryService
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.zBon.domain.service.ZBonService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.closing.TableDump
import org.example.project.testutils.seed.closing.execSql
import org.example.project.testutils.seed.closing.fundFirstShop
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.rawSetting
import org.example.project.testutils.testApp
import org.example.project.utils.TestOnlyApi
import org.example.project.utils.formatter.TimeProvider
import org.example.project.utils.formatter.registerTimeProvider
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.io.File
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a Z-Bon closing (`ZBonServiceImpl.createReport`) leaves when it fails or is refused, on the start code of its
 * move to records (H2, assertions on rows). Each case compares what changed between before and after the closing:
 * `zbon` and its summary rows, the `zbon_id` stamps on bill, t_order, cancellation, voucher, voucher_redeem,
 * table_session and kassenbuch_header, Kassenbuch headers and lines, `documents` rows (by type) and files under the
 * document root, `employee_tip_payout` rows, non-FREE tables and open sessions, `tse_transaction` and
 * `tse_signing_queue` rows; then, as lists, the new audit rows (operation, outcome, entity, failure reason), the
 * device's signing calls in order (method, process type, outcome) and the new Kassenbuch headers (type, Beleg-Nr,
 * signing status, whether a document is linked). [Outcome] holds all of it, so one assertion pins a case whole.
 *
 * The day ([closingDay]): shop 1 with a NORMAL TSE (QUEUE, or FAIL where a case says), anna 20.00 + 5.00 tip by card
 * and ben 20.00 + 2.00 tip in cash on 2026-03-02, the Ladenkasse funded 2.00 and a Tresor funded 10.00 and set as the
 * daily Geldtransit target. The full closing ([fullClosing], 22:00) pays anna 5.00 in cash, settles ben's 2.00 by
 * bank/payroll, takes a 3.00 top-up from the Tresor and counts 23.90; it books, in order, the aggregate, the top-up
 * (two legs, two Eigenbelege), the payout (one), the count's difference (one) and the Geldtransit (two legs, two),
 * and signs top-up IN leg, payout, difference and Geldtransit OUT leg in phase 2. The plain closing
 * ([plainClosing]) carries no payout, top-up or count.
 *
 * Faults come from three seams installed over the production graph:
 * - [ClosingDocuments], the production `KassenbuchDocuments` behind a delegate: its n-th `renderEigenbeleg` after
 *   [ClosingDocuments.failEigenbelegOn] throws a [PosException] before rendering; its `renderZBonReport` can throw
 *   before the delegate rendered, its `recordZBonReport` after the delegate recorded the Z-Bon PDF and its link, and
 *   the render runs a hook first ([ClosingDocuments.beforeZBonReport]);
 * - [FaultingRecords], the production `KassenbuchRecordRepository` (every Kassenbuch row writer's, through
 *   `KassenbuchEntryWriter`) whose `insertEntry` of the Geldtransit's Ladenkasse leg throws an [SQLException], once
 *   or every time;
 * - the [FaultingTseDevice] over the [RecordingTseDevice], behind [HoldingDevice], which can hold one
 *   `finishTransaction` until the test releases it.
 *
 * Two watchers sit over the production graph too: [LockWatchingEngine] notes while the closing holds its session-level
 * `CASH_LEDGER` lock, and [WatchedAuditWrites] which audit rows the injected `OperationAuditor` writes and whether the
 * lock was held at that moment.
 *
 * Pin what IS. Z8 and Z9 were flipped by lead ruling Q2 (b): from the start of its locked phase-1 transaction to the
 * recorded outcome a closing is not cancellable (the cancellation inside that transaction is pinned on Postgres, in
 * `ZBonClosingPostgresTest`).
 */
@DisplayName("Z-Bon closing failing or refused: what base leaves")
@Tag("testdb")
class ZBonClosingFailureCharacterisationTest {
    @TempDir
    lateinit var docRoot: File

    private val clock = GoldenClock()
    private val recording = RecordingTseDevice(clock, TseMode.NORMAL.name)
    private val faulting = FaultingTseDevice(recording)
    private val device = HoldingDevice(faulting)
    private val lockWatch = LockWatch()
    private val docs = ClosingDocuments(lockWatch)
    private val insertFaults = InsertFaults()
    private val favourites = CountingFavourites()

    /** The [CancellationException] the last [cancelledWhile]/[cancelledBySeam] request ended with. */
    private var cancellation: CancellationException? = null
    private lateinit var db: TestDbScope
    private val fixture by lazy { ClosingTippedDay(db.seed, DEVICE, "ZCF") }
    private var tresorId = 0L

    private fun overrides(scope: TestDbScope) =
        module {
            single<TseSignProvider> { device }
            single<TseAdminProvider> { recordingTseAdmin(recording, File(docRoot, "tse-export")) }
            single(createdAtStart = true) { TseSigningRetryService(get()) }
            single(createdAtStart = true) { TsePendingSweeper(get(), get(), get(), PendingSweepSources(get(), get(), get(), get())) }
            single<KassenbuchRecordRepository> { FaultingRecords(KassenbuchRecordRepositoryImpl(get<DatabaseEngine>()), insertFaults) { tresorId } }
            single<KassenbuchDocuments> {
                docs.also {
                    it.delegate = KassenbuchDocumentsImpl(get(), get(), get(), get())
                    it.scope = scope
                }
            }
            single<FavouriteProductService> { favourites.also { it.delegate = FavouriteProductServiceImpl(get(), get()) } }
            // The test database's engine and the production audit writes, watched: when the session lock is held, which audit rows are written.
            single<DatabaseEngine> { LockWatchingEngine(scope.engine, lockWatch) }
            single<AuditWriteRepository> { WatchedAuditWrites(AuditWriteRepositoryImpl(get()), lockWatch) }
        }

    // ── Z0: the reference closing ───────────────────────────────────────────────────────────────

    /** The full closing with no fault: what Z1, Z2, Z4 and Z6–Z9 are compared with. */
    @Test
    fun `Z0 the full closing with no fault books, signs and audits every leg`() =
        closingDay { client ->
            assertEquals(FULL_CLOSING, outcomeOf { reply(fullClosing(client)) })
        }

    // ── Z1–Z2: the Z-Bon PDF after the commit ───────────────────────────────────────────────────

    @Test
    fun `Z1 a Z-Bon PDF render failure leaves the closing committed, unlinked and signed`() =
        closingDay { client ->
            docs.zBonReportFault = ZBonReportFault.BEFORE_RENDER
            val outcome = outcomeOf { reply(fullClosing(client)) }
            assertEquals(
                FULL_CLOSING.copy(
                    delta = FULL_DELTA - "ZBON_REPORT documents" + ("documents" to 6) + ("files" to 6),
                    headers = closingHeaders("none", "SIGNED"),
                ),
                outcome,
            )
            assertEquals(null, aggregateLink(), "the aggregate stays unlinked")
        }

    @Test
    fun `Z2 a Z-Bon PDF record failure after the render leaves its file and no row`() =
        closingDay { client ->
            docs.zBonReportFault = ZBonReportFault.AFTER_RENDER
            val outcome = outcomeOf { reply(fullClosing(client)) }
            assertEquals(
                FULL_CLOSING.copy(
                    delta = FULL_DELTA - "ZBON_REPORT documents" + ("documents" to 6),
                    headers = closingHeaders("none", "SIGNED"),
                ),
                outcome,
            )
            assertEquals(null, aggregateLink(), "the aggregate stays unlinked")
        }

    // ── Z3–Z5: phase 1 failing ──────────────────────────────────────────────────────────────────

    /** The second Eigenbeleg of the closing is the top-up's IN leg (after its OUT leg); no SQL runs for the fault. */
    @Test
    fun `Z3 an in-closing Eigenbeleg render failure writes nothing and leaves the earlier PDF file`() =
        closingDay { client ->
            docs.failEigenbelegOn(2)
            val outcome = outcomeOf { reply(fullClosing(client)) }
            assertEquals(
                Outcome(
                    reply = "500 INTERNAL_ERROR: Eigenbeleg render failed (test fault)",
                    delta = mapOf("renders" to 2, "files" to 1),
                    audit = listOf("CREATE_REPORT|FAILED|FAILED|ERROR: PosException: Eigenbeleg render failed (test fault)"),
                ),
                outcome,
            )
            assertTrue(outcome.delta.getValue("renders") > 0 && "EIGENBELEG documents" !in outcome.delta, "renders, but no Eigenbeleg row")
        }

    /**
     * The CONSERVATIVE `withRetryThrows` around the bind re-runs phase 1 on the [SQLException] (the bind's `tx.run` runs
     * its block once). Lead ruling 6 (A″) flipped the renders: the six Eigenbelege were rendered once, before the
     * bind, and the retried attempt binds the same rendering, so `renders` is 6 and `files` 7 (base: 12 and 13, the
     * first attempt's six files left with no row). The rolled-back attempt is base's own and still consumed identity
     * values: the committed closing is `zbon_id` 2 (Z-Nr 1), and the tip payout header and the settlement row carry ids
     * past the rolled-back ones.
     */
    @Test
    fun `Z4 a serialization failure on the first attempt is retried once without rendering again and books the closing once`() =
        closingDay { client ->
            insertFaults.arm(times = 1, SQLException("could not serialize access due to concurrent update", "40001"))
            val outcome = outcomeOf { reply(fullClosing(client)) }
            assertEquals(
                FULL_CLOSING.copy(
                    delta = FULL_DELTA,
                    audit = listOf("PAY_OUT_EMPLOYEE_TIP|SUCCESS|11", "SETTLE_EMPLOYEE_TIP_BANK_PAYROLL|SUCCESS|4", "CREATE_REPORT|SUCCESS|2"),
                ),
                outcome,
            )
            assertEquals(1, insertFaults.thrown.get(), "the fault fired once")
            assertEquals(listOf("2", "1"), listOf(scalar("SELECT MAX(zbon_id) FROM zbon"), scalar("SELECT MAX(zbon_nummer) FROM zbon")))
        }

    /**
     * Lead ruling 6 (A″): phase 1 runs on `tx.run`, which runs its block once (no Exposed retry), and a unique
     * violation is not retryable for `withRetryThrows`: one attempt, one throw, the six Eigenbelege rendered once
     * before it and left with no row (base: Exposed's three attempts, 18 renders and files).
     */
    @Test
    fun `Z5 a non-retryable SQL failure after the renders writes nothing and leaves the rendered files`() =
        closingDay { client ->
            insertFaults.arm(times = Int.MAX_VALUE, SQLException("duplicate key value violates unique constraint", "23505"))
            val outcome = outcomeOf { reply(fullClosing(client)) }
            assertEquals(
                Outcome(
                    reply = "500 INTERNAL_ERROR: See server logs with traceId.",
                    delta = mapOf("renders" to 6, "files" to 6),
                    audit = listOf("CREATE_REPORT|FAILED|FAILED|ERROR: SQLException: duplicate key value violates unique constraint"),
                ),
                outcome,
            )
            assertEquals(1, insertFaults.thrown.get(), "one attempt, one throw")
        }

    // ── Z6–Z9: phase 2 ──────────────────────────────────────────────────────────────────────────

    /**
     * The device refuses the first leg (the top-up's IN leg): FAIL mode marks it FAILED and stops phase 2, so the payout,
     * the difference and the Geldtransit leg stay PENDING with no queue row. The `finally` still audits the in-closing
     * payout and settlement SUCCESS; the request answers 503 and `CREATE_REPORT` is FAILED for a committed closing.
     */
    @Test
    fun `Z6 a FAIL-mode TSE failure in phase 2 leaves the closing committed, the failed leg FAILED and the rest PENDING`() =
        closingDay(failureBehavior = TseFailureBehavior.FAIL) { client ->
            faulting.arm("startTransaction", Fault.Refuse(PosErrorCode.TSE_UNREACHABLE))
            val outcome = outcomeOf { reply(fullClosing(client)) }
            assertEquals(
                Outcome(
                    reply = "503 TSE_SIGNING_FAILED: TSE signing failed for Kassenbuch entry KB-2026-03-0003",
                    delta = FULL_DELTA - "tse_transaction",
                    audit =
                        listOf(
                            "PAY_OUT_EMPLOYEE_TIP|SUCCESS|6",
                            "SETTLE_EMPLOYEE_TIP_BANK_PAYROLL|SUCCESS|2",
                            "CREATE_REPORT|FAILED|FAILED|ERROR: PosException: TSE signing failed for Kassenbuch entry KB-2026-03-0003",
                        ),
                    device = listOf("startTransaction Kassenbeleg-V1 refused:TSE_UNREACHABLE"),
                    headers = closingHeaders("linked", "FAILED", "PENDING", "PENDING", "PENDING"),
                ),
                outcome,
            )
        }

    @Test
    fun `Z7 QUEUE mode with the device down queues every signable leg and answers 201`() =
        closingDay { client ->
            recording.up = false
            val outcome = outcomeOf { reply(fullClosing(client)) }
            assertEquals(
                FULL_CLOSING.copy(
                    delta = FULL_DELTA - "tse_transaction" + ("tse_signing_queue" to 4),
                    // The unreachable device throws before FaultingTseDevice logs the call.
                    device = emptyList(),
                    headers = closingHeaders("linked", "PENDING"),
                ),
                outcome,
            )
        }

    /**
     * The hold is the top-up leg's `finishTransaction`, the first phase-2 device call, and the request is cancelled
     * during it. Lead ruling Q2 (b): phase 2 runs under `NonCancellable` from the commit, so the cancellation no longer
     * stops the payout, difference and Geldtransit legs: all four are signed, the payout and settlement audit rows are
     * written SUCCESS and `CREATE_REPORT` is SUCCESS, exactly as for the uncancelled closing (Z0). The service call
     * returns its reply into the cancelled job. (Base: the later three legs PENDING with no queue row, the payout audit
     * FAILED, no settlement audit, `CREATE_REPORT` FAILED.)
     */
    @Test
    fun `Z8 a request cancelled during a phase-2 device call still signs every leg and audits the closing SUCCESS`() =
        closingDay {
            val hold = HoldingDevice.Hold()
            device.hold = hold
            val outcome = outcomeOf { cancelledWhile(hold) { serviceClosing() } }
            assertEquals(FULL_CLOSING.copy(reply = "returned job-cancelled=true"), outcome)
        }

    /**
     * The `renderZBonReport` seam cancels the request after the commit, before phase 2. Lead ruling Q2 (b): from the
     * commit to the recorded outcome the closing is not cancellable, so the Z-Bon PDF is still rendered, stored and
     * linked, the favourites are refreshed (`favourites` 1), every leg is signed, the in-closing payout and settlement
     * are audited and `CREATE_REPORT` is SUCCESS, exactly as for the uncancelled closing (Z0); phase 3 is skipped (Z15).
     * (Base: no Z-Bon PDF, no favourites refresh, every leg PENDING with no queue row, no in-closing audit row,
     * `CREATE_REPORT` FAILED naming the cancellation.)
     */
    @Test
    fun `Z9 a request cancelled after the commit and before phase 2 still signs every leg and audits the closing SUCCESS`() =
        closingDay {
            val outcome = outcomeOf { cancelledBySeam { serviceClosing() } }
            assertEquals(FULL_CLOSING.copy(reply = "returned job-cancelled=true"), outcome)
        }

    // ── Z12: phase 3, the card terminals' end of day ────────────────────────────────────────────

    /**
     * ZVT enabled with two connected terminals: phase 3 runs `CardSettlementService.executeSettlement` (production)
     * for each available terminal, in id order, with the closing's `zbon_id`. Terminal A's end of day succeeds and is
     * stored with that stamp; terminal B's device call throws, the service stores a failed row (also stamped) and throws,
     * and the closing swallows it: 201, and nothing else of the closing changes.
     */
    @OptIn(TestOnlyApi::class)
    @Test
    fun `Z12 ZVT enabled settles every available terminal with the closing's zbon_id and swallows one terminal's failure`() =
        closingDay { client ->
            val terminals = koin<CardTerminalService>()
            val ids =
                listOf("ZVT A", "ZVT B").map { name ->
                    terminals.registerTerminal(CardTerminalDto.CreateCardTerminalRequestDto(name, "10.0.0.1", 20007, "000000", 1L)).id
                }
            exec("UPDATE card_terminal SET is_connected = TRUE")
            val endOfDay = mutableListOf<String>()
            koin<CardTerminalServiceImpl>().attachClient(ids[0], zvtClient("ZVT A", fails = false, endOfDay), ZvtMessageHandler())
            koin<CardTerminalServiceImpl>().attachClient(ids[1], zvtClient("ZVT B", fails = true, endOfDay), ZvtMessageHandler())
            setZvtEnabled(true)
            try {
                val outcome = outcomeOf { reply(plainClosing(client)) }
                assertEquals(PLAIN_CLOSING.copy(delta = PLAIN_DELTA + ("card_settlement" to 2)), outcome)
                assertEquals(listOf("ZVT A", "ZVT B"), endOfDay, "one end of day per available terminal, in id order")
                assertEquals(
                    listOf("${ids[0]}|1|TRUE|0|2500", "${ids[1]}|1|FALSE|-1|0"),
                    rows("card_settlement", listOf("card_terminal_id", "zbon_id", "success", "result_code", "total_amount_cents"), "id"),
                    "both settlements carry the closing's zbon_id; the failed one is stored as failed",
                )
            } finally {
                setZvtEnabled(false)
            }
        }

    /**
     * The request is cancelled after the commit ([cancelledBySeam], at the Z-Bon PDF render) with ZVT enabled and a
     * connected terminal. Lead ruling Q2 (b): the closing's outcome is recorded as for Z0 (Z9), and phase 3, the
     * terminals' end of day, stays cancellable: it is skipped, no `card_settlement` row is written and the terminal is
     * never called.
     */
    @OptIn(TestOnlyApi::class)
    @Test
    fun `Z15 cancelled after the commit, the outcome is recorded and the card terminals' end of day is skipped`() =
        closingDay {
            val terminalId =
                koin<CardTerminalService>()
                    .registerTerminal(CardTerminalDto.CreateCardTerminalRequestDto("ZVT A", "10.0.0.1", 20007, "000000", 1L))
                    .id
            exec("UPDATE card_terminal SET is_connected = TRUE")
            val endOfDay = mutableListOf<String>()
            koin<CardTerminalServiceImpl>().attachClient(terminalId, zvtClient("ZVT A", fails = false, endOfDay), ZvtMessageHandler())
            setZvtEnabled(true)
            try {
                val outcome = outcomeOf { cancelledBySeam { serviceClosing() } }
                assertEquals(FULL_CLOSING.copy(reply = "returned job-cancelled=true"), outcome)
                assertEquals(emptyList(), endOfDay, "no end of day after a cancellation")
            } finally {
                setZvtEnabled(false)
            }
        }

    // ── Z13–Z14: what runs outside the closing's transaction and lock ───────────────────────────

    /**
     * The Z-Bon PDF is rendered with no transaction open and the session lock released, after the closing committed
     * (its `zbon` row is visible to a transaction of its own), and its row and link are recorded in one transaction of
     * their own. Z2 shows that a failure after the record rolls back both.
     */
    @Test
    fun `Z13 the Z-Bon PDF is rendered after the commit outside any transaction and recorded with its link in one transaction`() =
        closingDay { client ->
            val outcome = outcomeOf { reply(fullClosing(client)) }
            assertEquals(FULL_CLOSING, outcome)
            assertEquals(listOf("render tx=none lock=released zbon=1", "record tx=open lock=released"), docs.zBonReportSeen)
        }

    /**
     * Every audit row of the closing (the in-closing payout and settlement, then `CREATE_REPORT`) is written through the
     * injected `OperationAuditor` after the session lock was released, never while the closing holds it: under the
     * lock the closing owns the one pinned connection, and an independent audit transaction between two of its
     * transactions would run on it.
     */
    @Test
    fun `Z14 no audit row is written while the closing holds its session lock`() =
        closingDay { client ->
            // The day's seeding wrote audit rows of its own; only the closing's are watched.
            lockWatch.audits.clear()
            lockWatch.sessions.set(0)
            val outcome = outcomeOf { reply(fullClosing(client)) }
            assertEquals(FULL_CLOSING, outcome)
            assertEquals(1, lockWatch.sessions.get(), "the closing took the session lock once")
            assertEquals(
                listOf(
                    "PAY_OUT_EMPLOYEE_TIP lock=released",
                    "SETTLE_EMPLOYEE_TIP_BANK_PAYROLL lock=released",
                    "CREATE_REPORT lock=released",
                ),
                lockWatch.audits,
            )
        }

    /** A ZVT terminal double: only `endOfDay` is used; it records [name] and answers an approved 25.00 or throws. */
    private fun zvtClient(
        name: String,
        fails: Boolean,
        calls: MutableList<String>,
    ): ZvtClient =
        Proxy.newProxyInstance(ZvtClient::class.java.classLoader, arrayOf(ZvtClient::class.java)) { _, method, _ ->
            when (method.name) {
                "endOfDay" -> {
                    calls += name
                    if (fails) throw IllegalStateException("terminal $name unreachable (test fault)")
                    ZvtTransactionResult(approved = true, resultCode = 0, errorDescription = "", amountCents = 2500, cardType = 5, cardTypeName = "girocard")
                }
                "toString" -> "zvt-$name"
                "hashCode" -> name.hashCode()
                "equals" -> false
                else -> error("ZVT double: ${method.name} is not used by the closing")
            }
        } as ZvtClient

    private fun setZvtEnabled(enabled: Boolean) {
        upsertSetting(ConfigKey.ZVT_CONFIG, JsonObject(mapOf("enabled" to JsonPrimitive(enabled))).toString())
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    /** Setting [key] of the first shop as the raw JSON [json] (the H2 test's raw upsert): any stored row replaced. */
    private fun upsertSetting(
        key: ConfigKey,
        json: String,
    ) {
        val shop = db.seed.firstShop().shopId
        db.seed.deleteSetting(shop, key)
        db.seed.rawSetting(shop, key, json)
    }

    // ── Z10: open tables ────────────────────────────────────────────────────────────────────────

    @Test
    fun `Z10a an OPEN item refuses the closing with ZBON_TABLES_OPEN and writes nothing`() =
        closingDay(seedMore = { fixture.leaveTableOpen() }) { client ->
            val outcome = outcomeOf { reply(plainClosing(client)) }
            assertEquals(refusedAfterRender("409 ZBON_TABLES_OPEN: Table ZCFOPEN is occupied by open items - cannot create Z-report"), outcome)
        }

    @Test
    fun `Z10b a half-paid session refuses the closing like an open one`() =
        closingDay(seedMore = {
            val tws = db.seed.tableWithSession("ZCFHALF")
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.PAID)
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)
        }) { client ->
            val outcome = outcomeOf { reply(plainClosing(client)) }
            assertEquals(refusedAfterRender("409 ZBON_TABLES_OPEN: Table ZCFHALF is occupied by open items - cannot create Z-report"), outcome)
        }

    /** Training sessions are left out of the session filter, but their table is locked and inspected: 400, not 409. */
    @Test
    fun `Z10c an open training session on a table refuses the closing with VALIDATION_FAILED`() =
        closingDay(seedMore = {
            val tws = db.seed.tableWithSession("ZCFTRAIN")
            db.seed.rows.update("table_session", mapOf("is_training" to true), mapOf("table_session_id" to tws.sessionId))
        }) { client ->
            val outcome = outcomeOf { reply(plainClosing(client)) }
            assertEquals(refusedAfterRender("400 VALIDATION_FAILED: Table ZCFTRAIN is now occupied by session 3 - cannot create Z-report"), outcome)
        }

    @Test
    fun `Z10d an item-less session is completed, stamped and its table freed`() =
        closingDay(seedMore = { db.seed.tableWithSession("ZCFEMPTY") }) { client ->
            val outcome = outcomeOf { reply(plainClosing(client)) }
            assertEquals(
                PLAIN_CLOSING.copy(delta = PLAIN_DELTA + ("stamped table_session" to 3) + ("non-FREE r_table" to -1) + ("open table_session" to -1)),
                outcome,
            )
            assertEquals(listOf("FREE|∅", "true|1"), tableAndSession("ZCFEMPTY"))
        }

    @Test
    fun `Z10e a stale OCCUPIED table with a completed session is reset`() =
        closingDay(seedMore = {
            val tws = db.seed.tableWithSession("ZCFSTALE")
            db.seed.completeSession(tws.sessionId)
        }) { client ->
            val outcome = outcomeOf { reply(plainClosing(client)) }
            assertEquals(PLAIN_CLOSING.copy(delta = PLAIN_DELTA + ("stamped table_session" to 3) + ("non-FREE r_table" to -1)), outcome)
            assertEquals(listOf("FREE|∅", "true|1"), tableAndSession("ZCFSTALE"))
        }

    @Test
    fun `Z10f a non-FREE table without a session becomes FREE`() =
        closingDay(seedMore = {
            val table = db.seed.table("ZCFRES")
            db.seed.setTableStatus(table, TableStatus.RESERVED)
        }) { client ->
            val outcome = outcomeOf { reply(plainClosing(client)) }
            assertEquals(PLAIN_CLOSING.copy(delta = PLAIN_DELTA + ("non-FREE r_table" to -1)), outcome)
            assertEquals(listOf("FREE|∅"), tableAndSession("ZCFRES"))
        }

    @Test
    fun `Z10g a refused closing does not complete the item-less session of another table`() =
        closingDay(seedMore = {
            db.seed.tableWithSession("ZCFEMPTY")
            fixture.leaveTableOpen()
        }) { client ->
            val before = tableAndSession("ZCFEMPTY")
            val outcome = outcomeOf { reply(plainClosing(client)) }
            assertEquals(refusedAfterRender("409 ZBON_TABLES_OPEN: Table ZCFOPEN is occupied by open items - cannot create Z-report"), outcome)
            assertEquals(before, tableAndSession("ZCFEMPTY"), "rolled back")
            assertTrue(before[0].startsWith("OCCUPIED|") && before[1] == "false|∅", "the session was open before: $before")
        }

    // ── Z11: refusals before the report row ─────────────────────────────────────────────────────

    @Test
    fun `Z11a nothing to close is refused and consumes no Z-Nr`() =
        closingDay { client ->
            assertEquals("201", reply(plainClosing(client)))
            clock.at("2026-03-02T22:30")
            val outcome = outcomeOf { reply(plainClosing(client)) }
            assertEquals(refused("400 ZBON_NOTHING_TO_CLOSE: No open business to close for Z-report"), outcome)
            assertNextClosingIsNumber(client, 2)
        }

    /** The gate compares the highest-id locked fiscal entry's balance with the previous closing's `closing_balance`. */
    @Test
    fun `Z11b a balance mismatch is refused with base's text and consumes no Z-Nr`() =
        closingDay { client ->
            assertEquals("201", reply(plainClosing(client)))
            exec("UPDATE zbon SET closing_balance = closing_balance + 1 WHERE zbon_nummer = 1")
            clock.at("2026-03-02T22:30")
            db.seed.fundFirstShop("1.00")
            val outcome = outcomeOf { reply(plainClosing(client)) }
            assertEquals(
                refused("400 VALIDATION_FAILED: Kassenbuch balance mismatch - last closing balance: 1.00, current kassenbuch balance: 0.00"),
                outcome,
            )
            exec("UPDATE zbon SET closing_balance = closing_balance - 1 WHERE zbon_nummer = 1")
            assertNextClosingIsNumber(client, 2)
        }

    /** Z-Bon 1's `end_time` is moved past Z-Bon 2's, the period start of the third closing. */
    @Test
    fun `Z11c an overlapping period is refused with ZBON_PERIOD_OVERLAP and consumes no Z-Nr`() =
        closingDay { client ->
            assertEquals("201", reply(plainClosing(client)))
            clock.at("2026-03-03T22:00")
            db.seed.fundFirstShop("1.00")
            assertEquals("201", reply(plainClosing(client)))
            val firstEnd = scalar("SELECT end_time FROM zbon WHERE zbon_nummer = 1")
            exec("UPDATE zbon SET end_time = TIMESTAMP '2026-03-05 00:00:00' WHERE zbon_nummer = 1")
            clock.at("2026-03-04T22:00")
            db.seed.fundFirstShop("1.00")
            val outcome = outcomeOf { reply(plainClosing(client)) }
            assertEquals(
                refused(
                    "409 ZBON_PERIOD_OVERLAP: Z-report already exists for overlapping period: Z-Bon 1 ends at 2026-03-05T00:00, " +
                        "after the new period start 2026-03-03T22:00",
                ),
                outcome,
            )
            exec("UPDATE zbon SET end_time = TIMESTAMP '$firstEnd' WHERE zbon_nummer = 1")
            assertNextClosingIsNumber(client, 3)
        }

    @Test
    fun `Z11d an unknown employee is refused with 404 and consumes no Z-Nr`() =
        closingDay { client ->
            val outcome =
                outcomeOf {
                    refusalOf { koin<ZBonService>().createReport(UNKNOWN_EMPLOYEE, DEVICE, heldCapabilities = Capability.entries.toSet()) }
                }
            assertEquals(refused("404 EMPLOYEE_NOT_FOUND: Employee not found: $UNKNOWN_EMPLOYEE"), outcome)
            assertNextClosingIsNumber(client, 1)
        }

    /** A refusal: [reply], nothing changed, and the one `CREATE_REPORT` FAILED row naming the refusal's message. */
    private fun refused(reply: String) =
        Outcome(reply = reply, audit = listOf("CREATE_REPORT|FAILED|FAILED|ERROR: PosException: ${reply.substringAfter(": ")}"))

    /**
     * A refusal the closing's forecast does not decide (the table release's), flipped by lead ruling 6 (A″) with Q6 (a):
     * the plain closing needs a signer (its daily Geldtransit), so its two Geldtransit Eigenbelege are rendered before
     * the bind refuses; their files stay with no row (`renders` 2, `files` 2) and no row or id is written or burned.
     * Everything else is [refused]'s (base: no render, no file).
     */
    private fun refusedAfterRender(reply: String) = refused(reply).copy(delta = mapOf("renders" to 2, "files" to 2))

    /**
     * The seven headers the full closing books, in id order: the aggregate ([aggregateDoc]: the Z-Bon PDF linked or
     * not), the top-up's Tresor OUT leg, its Ladenkasse IN leg, the payout, the difference, the Geldtransit's Ladenkasse
     * OUT leg and its Tresor IN leg. [legs] are the four signable entries' statuses in signing order (one value: all four).
     */
    private fun closingHeaders(
        aggregateDoc: String,
        vararg legs: String,
    ): List<String> {
        val status = if (legs.size == 1) List(4) { legs[0] } else legs.toList()
        return listOf(
            "CASH_SALE 2026-03-0002 NOT_APPLICABLE doc=$aggregateDoc locked=TRUE",
            "CASH_TRANSFER_OUT 2026-03-0002 NOT_APPLICABLE doc=linked locked=FALSE",
            "CASH_TRANSFER_IN 2026-03-0003 ${status[0]} doc=linked locked=TRUE",
            "CASH_WITHDRAWAL 2026-03-0004 ${status[1]} doc=linked locked=TRUE",
            "CASH_SURPLUS 2026-03-0005 ${status[2]} doc=linked locked=TRUE",
            "CASH_TRANSFER_OUT 2026-03-0006 ${status[3]} doc=linked locked=TRUE",
            "CASH_TRANSFER_IN 2026-03-0003 NOT_APPLICABLE doc=linked locked=FALSE",
        )
    }

    private companion object {
        const val DEVICE = "zbon-failure-device"
        const val UNKNOWN_EMPLOYEE = "00000000-0000-0000-0000-00000000dead"

        /** What [snapshot] counts: label -> `SELECT COUNT(*) FROM <value>`. */
        /** The boolean columns [rows] dumps: their text is H2's (`TRUE`/`FALSE`). */
        val BOOLEAN_COLUMNS = setOf("success", "is_locked")

        val COUNTS =
            linkedMapOf(
                "zbon" to "zbon",
                "zbon_stamm_terminals" to "zbon_stamm_terminals",
                "tax_group" to "tax_group",
                "zbon_payment_summary" to "zbon_payment_summary",
                "zbon_promotion_summary" to "zbon_promotion_summary",
                "employee_zbon_summary" to "employee_zbon_summary",
                "employee_zbon_payment_breakdown" to "employee_zbon_payment_breakdown",
                "stamped bill" to "bill WHERE zbon_id IS NOT NULL",
                "stamped t_order" to "t_order WHERE zbon_id IS NOT NULL",
                "stamped cancellation" to "cancellation WHERE zbon_id IS NOT NULL",
                "stamped voucher" to "voucher WHERE zbon_id IS NOT NULL",
                "stamped voucher_redeem" to "voucher_redeem WHERE zbon_id IS NOT NULL",
                "stamped table_session" to "table_session WHERE zbon_id IS NOT NULL",
                "stamped kassenbuch_header" to "kassenbuch_header WHERE zbon_id IS NOT NULL",
                "kassenbuch_header" to "kassenbuch_header",
                "locked kassenbuch_header" to "kassenbuch_header WHERE is_locked = TRUE",
                "kassenbuch_line_item" to "kassenbuch_line_item",
                "documents" to "documents",
                "EIGENBELEG documents" to "documents WHERE file_type = 'EIGENBELEG'",
                "ZBON_REPORT documents" to "documents WHERE file_type = 'ZBON_REPORT'",
                "employee_tip_payout" to "employee_tip_payout",
                "non-FREE r_table" to "r_table WHERE table_status <> 'FREE'",
                "open table_session" to "table_session WHERE completed = FALSE",
                "tse_transaction" to "tse_transaction",
                "tse_signing_queue" to "tse_signing_queue",
                "card_settlement" to "card_settlement",
            )

        /** What the full closing changes with no fault (Z0). */
        val FULL_DELTA =
            mapOf(
                "zbon" to 1,
                "zbon_stamm_terminals" to 1,
                "tax_group" to 1,
                "zbon_payment_summary" to 2,
                "employee_zbon_summary" to 2,
                "employee_zbon_payment_breakdown" to 2,
                "stamped bill" to 2,
                "stamped table_session" to 2,
                "stamped kassenbuch_header" to 6,
                "kassenbuch_header" to 7,
                "locked kassenbuch_header" to 6,
                "kassenbuch_line_item" to 9,
                "documents" to 7,
                "EIGENBELEG documents" to 6,
                "ZBON_REPORT documents" to 1,
                "employee_tip_payout" to 2,
                "tse_transaction" to 4,
                "renders" to 6,
                "zbonPdf calls" to 1,
                "files" to 7,
                "favourites" to 1,
            )

        val FULL_CLOSING =
            Outcome(
                reply = "201",
                delta = FULL_DELTA,
                audit = listOf("PAY_OUT_EMPLOYEE_TIP|SUCCESS|6", "SETTLE_EMPLOYEE_TIP_BANK_PAYROLL|SUCCESS|2", "CREATE_REPORT|SUCCESS|1"),
                device = List(4) { listOf("startTransaction Kassenbeleg-V1 ok", "finishTransaction Kassenbeleg-V1 ok") }.flatten(),
                headers =
                    listOf(
                        "CASH_SALE 2026-03-0002 NOT_APPLICABLE doc=linked locked=TRUE",
                        "CASH_TRANSFER_OUT 2026-03-0002 NOT_APPLICABLE doc=linked locked=FALSE",
                        "CASH_TRANSFER_IN 2026-03-0003 SIGNED doc=linked locked=TRUE",
                        "CASH_WITHDRAWAL 2026-03-0004 SIGNED doc=linked locked=TRUE",
                        "CASH_SURPLUS 2026-03-0005 SIGNED doc=linked locked=TRUE",
                        "CASH_TRANSFER_OUT 2026-03-0006 SIGNED doc=linked locked=TRUE",
                        "CASH_TRANSFER_IN 2026-03-0003 NOT_APPLICABLE doc=linked locked=FALSE",
                    ),
            )

        /** What the plain closing (no payout, top-up or count) changes: the aggregate and the Geldtransit, its OUT leg signed. */
        val PLAIN_DELTA =
            mapOf(
                "zbon" to 1,
                "zbon_stamm_terminals" to 1,
                "tax_group" to 1,
                "zbon_payment_summary" to 2,
                "employee_zbon_summary" to 2,
                "employee_zbon_payment_breakdown" to 2,
                "stamped bill" to 2,
                "stamped table_session" to 2,
                "stamped kassenbuch_header" to 3,
                "kassenbuch_header" to 3,
                "locked kassenbuch_header" to 3,
                "kassenbuch_line_item" to 5,
                "documents" to 3,
                "EIGENBELEG documents" to 2,
                "ZBON_REPORT documents" to 1,
                "tse_transaction" to 1,
                "renders" to 2,
                "zbonPdf calls" to 1,
                "files" to 3,
                "favourites" to 1,
            )

        val PLAIN_CLOSING =
            Outcome(
                reply = "201",
                delta = PLAIN_DELTA,
                audit = listOf("CREATE_REPORT|SUCCESS|1"),
                device = listOf("startTransaction Kassenbeleg-V1 ok", "finishTransaction Kassenbeleg-V1 ok"),
                headers =
                    listOf(
                        "CASH_SALE 2026-03-0002 NOT_APPLICABLE doc=linked locked=TRUE",
                        "CASH_TRANSFER_OUT 2026-03-0003 SIGNED doc=linked locked=TRUE",
                        "CASH_TRANSFER_IN 2026-03-0002 NOT_APPLICABLE doc=linked locked=FALSE",
                    ),
            )
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────

    private suspend fun assertNextClosingIsNumber(
        client: HttpClient,
        expected: Long,
    ) {
        clock.at("${clock.now.date}T23:30")
        db.seed.fundFirstShop("1.00")
        val response = plainClosing(client)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        assertEquals(expected.toString(), scalar("SELECT MAX(zbon_nummer) FROM zbon"), "the next closing's Z-Nr")
    }

    /** `<table status>|<current session id or ∅>`, then `<completed>|<zbon_id or ∅>` of its sessions, by id. */
    private fun tableAndSession(tableNumber: String): List<String> {
        val table =
            db.sql
                .rows("SELECT table_id, table_status, current_table_session_id FROM r_table WHERE table_number = ?", tableNumber)
                .single()
        val sessions =
            db.sql
                .rows("SELECT completed, zbon_id FROM table_session WHERE table_id = ? ORDER BY table_session_id", table["table_id"])
                .map { "${it["completed"]}|${it["zbon_id"] ?: "∅"}" }
        return listOf("${table["table_status"]}|${table["current_table_session_id"] ?: "∅"}") + sessions
    }

    private fun aggregateLink(): String? = scalar("SELECT linked_document_id FROM kassenbuch_header WHERE is_zbon_aggregate = TRUE")

    private fun exec(sql: String) = db.execSql(sql)

    private fun scalar(sql: String): String? = db.sql.strings(sql).first()

    private inline fun <reified T : Any> koin(): T = GlobalContext.get().get()

    private fun admin(): String =
        db.seed
            .employeeByUsername("admin")
            .id
            .toString()

    private val payouts
        get() =
            listOf(
                ZBonDto.CreateTipPayoutRequestDto(employeeId = fixture.waiters.getValue("anna").toString(), amount = "5.00"),
                ZBonDto.CreateTipPayoutRequestDto(
                    employeeId = fixture.waiters.getValue("ben").toString(),
                    amount = "2.00",
                    method = TipPayoutMethod.BANK_PAYROLL,
                ),
            )

    private fun fullRequest() =
        ZBonDto.CreateZBonRequestDto(
            countedAmount = "23.90",
            tipPayouts = payouts,
            topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresorId, amount = "3.00"),
        )

    /** `POST /api/z-bon` with the full closing's request, as admin. */
    private suspend fun fullClosing(client: HttpClient) = fixture.closeWith(client, fullRequest())

    /** `POST /api/z-bon` with no payout, top-up or count, as admin. */
    private suspend fun plainClosing(client: HttpClient) = fixture.closeWith(client, ZBonDto.CreateZBonRequestDto())

    /** The full closing through the service, as the route calls it (every capability held). */
    private suspend fun serviceClosing(): Any {
        val request = fullRequest()
        return koin<ZBonService>().createReport(
            employeeId = admin(),
            deviceId = DEVICE,
            countedAmount = request.countedAmount,
            tipPayouts = request.tipPayouts,
            heldCapabilities = Capability.entries.toSet(),
            topUp = request.topUp,
        )
    }

    /** `201`, or `<status> <code>: <detail>` of a refusal. */
    private suspend fun reply(response: io.ktor.client.statement.HttpResponse): String {
        if (response.status == HttpStatusCode.Created) return "201"
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        return "${response.status.value} ${body["code"]?.jsonPrimitive?.content}: ${body["detail"]?.jsonPrimitive?.content}"
    }

    /** `<status> <code>: <message>` of the [PosException] [call] throws, or `<class>: <message>` of anything else. */
    private suspend fun refusalOf(call: suspend () -> Any?): String {
        try {
            call()
        } catch (e: PosException) {
            return "${e.httpStatus.value} ${e.code.name}: ${e.message}"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return "${e::class.simpleName}: ${e.message}"
        }
        return "returned"
    }

    /**
     * Runs [call] in its own coroutine; once the device holds its `finishTransaction`, cancels that coroutine's job,
     * then releases the device and waits for the coroutine to end. `<returned|cancelled> job-cancelled=<bool>`.
     */
    private suspend fun cancelledWhile(
        hold: HoldingDevice.Hold,
        call: suspend () -> Any?,
    ): String =
        coroutineScope {
            var outcome = "returned"
            val job =
                launch(Dispatchers.Default) {
                    try {
                        call()
                    } catch (e: CancellationException) {
                        outcome = "cancelled"
                        cancellation = e
                        throw e
                    }
                }
            hold.entered.await()
            job.cancel()
            hold.release.complete(Unit)
            job.join()
            "$outcome job-cancelled=${job.isCancelled}"
        }

    /** Runs [call] in its own coroutine whose job [ClosingDocuments.beforeZBonReport] cancels, then waits for it. */
    private suspend fun cancelledBySeam(call: suspend () -> Any?): String =
        coroutineScope {
            var outcome = "returned"
            var fired = false
            val job =
                launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                    try {
                        call()
                    } catch (e: CancellationException) {
                        outcome = "cancelled"
                        cancellation = e
                        throw e
                    }
                }
            docs.beforeZBonReport = {
                docs.beforeZBonReport = null
                fired = true
                job.cancel()
                currentCoroutineContext().ensureActive()
            }
            job.start()
            job.join()
            check(fired) { "the seam never fired" }
            "$outcome job-cancelled=${job.isCancelled}"
        }

    /**
     * The audit `reason` the cancelled request's rows carry, built from the [CancellationException] the request ended
     * with, so a coroutines upgrade that renames the job class changes both sides alike.
     */
    private fun cancelledReason(): String {
        val e = checkNotNull(cancellation) { "the request did not end with a CancellationException" }
        return "ERROR: ${e::class.simpleName}: ${e.message}"
    }

    // ── the day every case starts from ──────────────────────────────────────────────────────────

    private fun closingDay(
        failureBehavior: TseFailureBehavior = TseFailureBehavior.QUEUE,
        seedMore: () -> Unit = {},
        block: suspend (HttpClient) -> Unit,
    ) {
        val cache = DeviceCacheState.takeAndReset()
        try {
            // The scope opens first: the overrides' engine and their createdAtStart singles need it as Koin starts.
            TestDbScope.open().use { scope ->
                db = scope
                testApp(setupData = {
                    seed(failureBehavior)
                    seedMore()
                }, overrides = listOf(overrides(scope)), engine = { scope.engine }) { client ->
                    try {
                        clock.at("2026-03-02T22:00")
                        block(client)
                    } finally {
                        restore()
                    }
                }
            }
        } finally {
            registerTimeProvider(TimeProvider.SYSTEM_DEFAULT)
            BillNumberTracker.clearAll()
            cache.restore()
        }
    }

    private fun seed(failureBehavior: TseFailureBehavior) {
        registerTimeProvider(clock)
        clock.at("2026-03-02T08:00")
        db.seed.shop()
        runBlocking {
            ShopConfigurationManager.setTseConfig(
                TseConfigDto.TseConfig(mode = TseMode.NORMAL, timeAdminPin = "86420", failureBehavior = failureBehavior),
            )
        }
        setDocumentStorage(docRoot.absolutePath)
        clock.at("2026-03-02T10:00")
        val first = db.seed.firstShop().shopId
        fixture.seed(listOf(SeededTippedDay.Sale("anna", "5.00", byCard = true), SeededTippedDay.Sale("ben", "2.00")))
        // The fixture creates a shop of its own; only the first is read, so the second is removed again.
        db.seed.deleteShopsExcept(first)
        clock.at("2026-03-02T11:00")
        fixture.fund(null, "2.00")
        tresorId = fixture.routeTakingsToSafe()
        fixture.fund(tresorId, "10.00")
        clock.at("2026-03-02T12:00")
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    private fun setDocumentStorage(path: String) {
        upsertSetting(ConfigKey.DOCUMENT_STORAGE_CONFIG, JsonObject(mapOf("path" to JsonPrimitive(path))).toString())
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    private suspend fun restore() {
        ShopConfigurationManager.setTseConfig(
            TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
        )
        fixture.stopRoutingToSafe()
        db.seed.deleteSetting(db.seed.firstShop().shopId, ConfigKey.DOCUMENT_STORAGE_CONFIG)
        ShopConfigurationManager.refreshConfiguration()
    }

    // ── what a case observes ────────────────────────────────────────────────────────────────────

    /**
     * What a closing changed: its [reply] (`201`, a refusal, or how a cancelled request ended), the non-zero count
     * changes ([delta], by [COUNTS] label plus `renders`, `zbonPdf calls`, `files`), and the audit rows, device calls and
     * Kassenbuch headers it added.
     */
    data class Outcome(
        val reply: String,
        val delta: Map<String, Int> = emptyMap(),
        val audit: List<String> = emptyList(),
        val device: List<String> = emptyList(),
        val headers: List<String> = emptyList(),
    )

    private class Snapshot(
        val counts: Map<String, Int>,
        val audit: List<String>,
        val device: List<String>,
        val headers: List<String>,
    )

    /** Runs [closing] between two snapshots and returns what changed. */
    private suspend fun outcomeOf(closing: suspend () -> String): Outcome {
        val before = snapshot()
        val reply = closing()
        val after = snapshot()
        val delta =
            after.counts
                .mapValues { (key, value) -> value - before.counts.getValue(key) }
                .filterValues { it != 0 }
        return Outcome(
            reply = reply,
            delta = delta,
            audit = after.audit.drop(before.audit.size),
            device = after.device.drop(before.device.size),
            headers = after.headers.drop(before.headers.size),
        )
    }

    private fun snapshot(): Snapshot =
        run {
            val counts = COUNTS.mapValues { (_, from) -> count(from) }.toMutableMap()
            counts["renders"] = docs.renders.get()
            counts["zbonPdf calls"] = docs.zBonReports.get()
            counts["files"] = docRoot.walk().count { it.isFile }
            counts["favourites"] = favourites.calls.get()
            Snapshot(
                counts = counts,
                // `<operation>|SUCCESS|<entity_id>`, or `<operation>|FAILED|<entity_id>|<reason>` verbatim, by id.
                audit =
                    rows("transaction_audit_log", listOf("operation", "reason", "entity_id"), "id").map { line ->
                        val (operation, reason, entityId) = line.split("|", limit = 3)
                        if (reason == "Success") "$operation|SUCCESS|$entityId" else "$operation|FAILED|$entityId|$reason"
                    },
                // `<method> <process type> <outcome>`, in call order.
                device =
                    faulting.log().lines().filter { it.isNotEmpty() }.map { line ->
                        val method = line.split(" ")[1]
                        val type = line.substringAfter(" type=").substringBefore(" tanr=")
                        "$method $type ${line.substringAfterLast(" outcome=")}"
                    },
                headers =
                    rows(
                        "kassenbuch_header",
                        listOf("entry_type", "beleg_nr", "tse_signing_status", "linked_document_id", "is_locked"),
                        "id",
                    ).map { line ->
                        val cells = line.split("|")
                        "${cells[0]} ${cells[1]} ${cells[2]} doc=${if (cells[3] == "∅") "none" else "linked"} locked=${cells[4]}"
                    },
            )
        }

    private fun rows(
        table: String,
        columns: List<String>,
        orderBy: String,
    ): List<String> =
        TableDump(db.sql)
            .dump(table, columns, orderBy, cell = ::h2Boolean)
            .lines()
            .drop(1)
            .filter { it.isNotEmpty() }

    /**
     * A boolean as H2 printed it (`TRUE`/`FALSE`): Postgres's `getString` gives `t`/`f`. Only for the boolean columns
     * this file dumps, so every expected line keeps its H2 text.
     */
    private fun h2Boolean(
        column: String,
        value: String,
        @Suppress("UNUSED_PARAMETER") row: Map<String, String?>,
    ): String =
        if (column in BOOLEAN_COLUMNS) {
            when (value) {
                "t" -> "TRUE"
                "f" -> "FALSE"
                else -> value
            }
        } else {
            value
        }

    /** Rows matching `FROM <from>`, committed. */
    private fun count(from: String): Int = db.sql.long("SELECT COUNT(*) FROM $from").toInt()

    // ── the seams ───────────────────────────────────────────────────────────────────────────────

    enum class ZBonReportFault { BEFORE_RENDER, AFTER_RENDER }

    /**
     * The production [KassenbuchDocuments] ([delegate]). Counts every `renderEigenbeleg` ([renders]); the n-th after
     * [failEigenbelegOn] throws a [PosException] before anything is rendered. Counts every `renderZBonReport`
     * ([zBonReports]); [zBonReportFault] makes the render throw before the delegate rendered anything
     * (`BEFORE_RENDER`), or the record throw after the delegate recorded the row and its link inside the caller's
     * transaction (`AFTER_RENDER`). [beforeZBonReport] runs first in the render. [zBonReportSeen] notes, per half,
     * whether a transaction was open and the session lock held.
     */
    private class ClosingDocuments(
        private val lockWatch: LockWatch,
    ) : KassenbuchDocuments {
        lateinit var delegate: KassenbuchDocuments
        val renders = AtomicInteger()
        val zBonReports = AtomicInteger()

        /** One line per Z-Bon PDF half: whether a transaction was open, whether the session lock was held, and (render) the committed closings. */
        val zBonReportSeen: MutableList<String> = CopyOnWriteArrayList()

        @Volatile var zBonReportFault: ZBonReportFault? = null

        @Volatile var beforeZBonReport: (suspend () -> Unit)? = null

        @Volatile private var failAt: Int? = null

        fun failEigenbelegOn(n: Int) {
            failAt = renders.get() + n
        }

        override suspend fun renderEigenbeleg(content: EigenbelegContent): RenderedEigenbeleg {
            val n = renders.incrementAndGet()
            if (n == failAt) {
                failAt = null
                throw PosException(PosErrorCode.INTERNAL_ERROR, HttpStatusCode.InternalServerError, "Eigenbeleg render failed (test fault)")
            }
            return delegate.renderEigenbeleg(content)
        }

        override fun recordEigenbeleg(rendered: RenderedEigenbeleg): Long = delegate.recordEigenbeleg(rendered)

        override suspend fun renderZBonReport(zBon: ZBonDto.ZBonResponseDto): RenderedDocument {
            zBonReports.incrementAndGet()
            beforeZBonReport?.invoke()
            zBonReportSeen += "render ${transactionState()} ${lockWatch.state()} zbon=${committedZBons()}"
            if (zBonReportFault == ZBonReportFault.BEFORE_RENDER) throw zBonReportFailure()
            return delegate.renderZBonReport(zBon)
        }

        override fun recordZBonReport(
            rendered: RenderedDocument,
            employeeId: UUID,
            kassenbuchHeaderId: Long?,
        ): Long {
            zBonReportSeen += "record ${transactionState()} ${lockWatch.state()}"
            val id = delegate.recordZBonReport(rendered, employeeId, kassenbuchHeaderId)
            if (zBonReportFault == ZBonReportFault.AFTER_RENDER) throw zBonReportFailure()
            return id
        }

        /** The test database, set by the Koin binding; the transaction state is asked of its engine. */
        lateinit var scope: TestDbScope

        private fun transactionState() = if (scope.engine.transactor.isInTransaction()) "tx=open" else "tx=none"

        /** The committed `zbon` rows, read on a connection of its own (called with none open, or it reads the caller's). */
        private fun committedZBons(): String =
            if (scope.engine.transactor.isInTransaction()) {
                "unread"
            } else {
                scope.sql.long("SELECT COUNT(*) FROM zbon").toString()
            }

        private fun zBonReportFailure() = PosException(PosErrorCode.INTERNAL_ERROR, HttpStatusCode.InternalServerError, "Z-Bon PDF failed (test fault)")

        override suspend fun copyDocument(
            sourceDocumentId: Long,
            copiedBy: UUID,
        ): Long = delegate.copyDocument(sourceDocumentId, copiedBy)

        override suspend fun documentBytes(documentId: Long): ByteArray = delegate.documentBytes(documentId)

        override fun documentExists(documentId: Long): Boolean = delegate.documentExists(documentId)

        override fun linkedDocumentOf(documentId: Long?): DocumentSummaryDto? = delegate.linkedDocumentOf(documentId)

        override fun storedZBonReportId(linkedDocumentIds: List<Long>): Long? = delegate.storedZBonReportId(linkedDocumentIds)

        override fun zBonReportPdf(zBon: ZBonDto.ZBonResponseDto): ByteArray = delegate.zBonReportPdf(zBon)

        override fun kassenmeldungPdf(data: ShopConfigurationDto.KassenMeldungResponseDto): ByteArray = delegate.kassenmeldungPdf(data)
    }

    /** When the closing holds its session-level lock ([held]), how often it took it ([sessions]), and the audit rows written meanwhile. */
    private class LockWatch {
        @Volatile var held = false
        val sessions = AtomicInteger()

        /** `<operation> lock=<held|released>`, one per audit row [WatchedAuditWrites] wrote, in write order. */
        val audits: MutableList<String> = CopyOnWriteArrayList()

        fun state() = if (held) "lock=held" else "lock=released"
    }

    /** The production engine ([delegate]) whose `withSessionLock` marks [watch] held while its block runs. */
    private class LockWatchingEngine(
        private val delegate: DatabaseEngine,
        private val watch: LockWatch,
    ) : DatabaseEngine by delegate {
        override val writeLock: WriteLock =
            object : WriteLock by delegate.writeLock {
                override suspend fun <T> withSessionLock(
                    key: LockKey,
                    block: suspend () -> T,
                ): T =
                    delegate.writeLock.withSessionLock(key) {
                        watch.sessions.incrementAndGet()
                        watch.held = true
                        try {
                            block()
                        } finally {
                            watch.held = false
                        }
                    }
            }
    }

    /** The production audit writes ([delegate]); notes each transaction-audit row's operation and the lock state in [watch]. */
    private class WatchedAuditWrites(
        private val delegate: AuditWriteRepository,
        private val watch: LockWatch,
    ) : AuditWriteRepository by delegate {
        override fun insertTransactionAudit(row: NewTransactionAudit): Long {
            watch.audits += "${row.operation} ${watch.state()}"
            return delegate.insertTransactionAudit(row)
        }
    }

    /** The armed [SQLException] of [FaultingRecords]: thrown up to `times` more times, counted in [thrown]. */
    private class InsertFaults {
        val thrown = AtomicInteger()

        @Volatile var remaining = 0

        @Volatile var failure: SQLException? = null

        fun arm(
            times: Int,
            failure: SQLException,
        ) {
            remaining = times
            this.failure = failure
        }
    }

    /**
     * The production [KassenbuchRecordRepository] ([delegate]) whose `insertEntry` of the daily Geldtransit's
     * Ladenkasse leg (a CASH_TRANSFER_OUT whose counterparty is the Tresor [tresorId]; the top-up's OUT leg is the
     * Tresor's own, its counterparty the Ladenkasse) throws the armed [InsertFaults.failure]. No SQL runs for a throwing call.
     */
    private class FaultingRecords(
        private val delegate: KassenbuchRecordRepository,
        private val faults: InsertFaults,
        private val tresorId: () -> Long,
    ) : KassenbuchRecordRepository by delegate {
        override fun insertEntry(
            entry: NewKassenbuchEntry,
            cashBookId: Long,
            openingBalance: BigDecimal,
            createdAt: kotlinx.datetime.LocalDateTime,
        ): Long {
            val armed = faults.failure
            val geldtransitLeg = entry.entryType == KassenbuchEntryType.CASH_TRANSFER_OUT && entry.counterpartyBookId == tresorId()
            if (armed != null && faults.remaining > 0 && geldtransitLeg) {
                faults.remaining -= 1
                faults.thrown.incrementAndGet()
                throw armed
            }
            return delegate.insertEntry(entry, cashBookId, openingBalance, createdAt)
        }
    }

    /** The production [FavouriteProductService] ([delegate]) that counts `updateFavourites` calls. */
    private class CountingFavourites : FavouriteProductService {
        lateinit var delegate: FavouriteProductService
        val calls = AtomicInteger()

        override suspend fun updateFavourites(
            limit: Int,
            periodDays: Int,
        ) {
            calls.incrementAndGet()
            delegate.updateFavourites(limit, periodDays)
        }

        override suspend fun getFavouritesWithAnalytics(periodDays: Int): FavouriteProductDto.FavouriteProductListResponseDto =
            delegate.getFavouritesWithAnalytics(periodDays)
    }

    /** [delegate] whose next `finishTransaction` after [hold] is set waits for the test, then signs. */
    private class HoldingDevice(
        private val delegate: TseSignProvider,
    ) : TseSignProvider by delegate {
        /** One held call: [entered] completes when it starts, it signs once [release] completes. */
        class Hold {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
        }

        @Volatile var hold: Hold? = null

        override suspend fun finishTransaction(
            transactionNumber: Long,
            processData: String,
            clientId: String,
            processType: String,
        ): TseDto.SignResultDto {
            val held = hold ?: return delegate.finishTransaction(transactionNumber, processData, clientId, processType)
            hold = null
            held.entered.complete(Unit)
            // A device call in flight is not interrupted by the caller's cancellation: it returns when the device answers.
            return withContext(NonCancellable) {
                held.release.await()
                delegate.finishTransaction(transactionNumber, processData, clientId, processType)
            }
        }
    }
}
