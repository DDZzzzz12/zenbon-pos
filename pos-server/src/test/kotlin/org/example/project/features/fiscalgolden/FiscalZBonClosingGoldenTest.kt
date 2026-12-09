package org.example.project.features.fiscalgolden

import io.ktor.client.HttpClient
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.tse.data.service.PendingSweepSources
import org.example.project.features.tse.data.service.TsePendingSweeper
import org.example.project.features.tse.data.service.TseSigningRetryService
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.zBon.domain.service.ZBonService
import org.example.project.testutils.TestDatabase
import org.example.project.testutils.TestDb
import org.example.project.testutils.seed.BootDefaults
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.seed.asDbBoolean
import org.example.project.testutils.testApp
import org.example.project.utils.formatter.TimeProvider
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.registerTimeProvider
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The `zbon-closing` goldens: what a Z-Bon closing leaves that the slice-1 goldens (`zbon/`, `rows/`, `signing/`) and the
 * in-closing goldens (`kassenbuch-writes/in-closing/`) do not pin, recorded on the start code
 * of the closing's move to records.
 *
 * - G1, over [FiscalGoldenScenario]'s one closing, read at `2026-03-04T08:00`:
 *   - `audit.txt`: every `transaction_audit_log` row whose operation is `CREATE_REPORT` or whose `timestamp` is the
 *     closing's (the scenario clock stands at 22:00 for the closing step only), then every `entry_log` row whose
 *     operation is `CREATE_REPORT` or whose `created_at` is that time; all columns the audit writer sets, by id. No
 *     column is left out: every one of them is on the scenario clock or fixed;
 *   - `reads/<read>.json`: every Z-Bon read of `ZBonService` over that closing. `getZBonPdfBytes` is recorded as the
 *     stored `ZBON_REPORT` document's id, whether the read returned exactly that file's bytes, and the N4 summary of
 *     those bytes (page count and the SHA-256 of their text). Not the SHA-256 of the bytes: OpenPDF stamps every
 *     render with the wall clock (`/CreationDate`, `/ModDate`, `/ID`), so the stored file differs on every run.
 * - G2, a [SeededTippedDay] day (the TSE override [FiscalInClosingWriteGoldenTest] installs) with four tables set
 *   up at 12:00, closed at 22:00 with `fixture.close`:
 *   - T1 an item-less session holding one CANCELLED line (abandoned), T2 OCCUPIED pointing at a completed session
 *     (stale), T3 RESERVED with no session, T4 FREE and untouched;
 *   - `tables/r_table.txt`, `tables/table_session.txt` and `tables/cards.json`: the table-status cards the closing
 *     broadcast, read from an SSE connection registered on [NotificationHub] around the request, each without its
 *     wall-clock `timestamp` key (`NotificationDto.TableStatusUpdateDto.timestamp`, `Clock.System.now()`).
 *   - `reads/getOpenPeriodTips-open-period.json`: the open period's tips read at 22:00, just before that closing.
 * - G4, every audit column of the rows a full closing writes (its in-closing payout and settlement included) and of one
 *   refused closing (`in-closing/audit.txt`, `refused/audit.txt`).
 * - G3, a Kassenbuch-only first closing: a fresh install with one Privateinlage at 11:00 and no session, closed at
 *   22:00 (`kassenbuch-only/reply.json`, `kassenbuch-only/rows/zbon.txt`).
 *
 * Every text goes through one [GoldenNormalizer] (N1, N2; N6 on a `documents` dump only, none here). Every case
 * runs on its own `TestDb` database (embedded Postgres; boot defaults by [BootDefaults], rows through [TestSeed]).
 */
@Tag("testdb")
class FiscalZBonClosingGoldenTest {
    @TempDir
    lateinit var docRoot: File

    /** The scenario's database, set by each case from its result. */
    private lateinit var sql: TestSql

    // ── G1 ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `G1 the scenario closing's audit rows and reads match the goldens`() =
        FiscalGoldenScenario(docRoot).app { _, result ->
            sql = result.sql
            val normalizer = GoldenNormalizer(docRoot.absolutePath, result.runDate)
            val service = GlobalContext.get().get<ZBonService>()
            val texts = linkedMapOf<String, String>()
            texts["audit.txt"] = closingAudit()
            texts.putAll(reads(service, result))

            val normalized = texts.mapValues { (_, text) -> normalizer.normalize(text) }
            val landmarks: () -> Unit = {
                val rows = texts.getValue("audit.txt").lines().filter { "|CREATE_REPORT|" in it }
                assertTrue(rows.any { "|CREATE_REPORT|Z-report|${result.closing.id}|Z-Bon 1|" in it }, "no CREATE_REPORT row named Z-Bon 1: $rows")
            }
            GoldenFiles.assertAll(normalized.map { (name, text) -> { GoldenFiles.assertText("$DIR/$name", text) } } + listOf(landmarks))
        }

    /**
     * The audit rows of the scenario's closing: `CREATE_REPORT`, and everything stamped at the closing's time (the
     * scenario clock stands at `2026-03-02T22:00` for the closing step and nothing else), by id.
     */
    private fun closingAudit(): String {
        val auditIds = idsOf("transaction_audit_log", "timestamp")
        val logIds = idsOf("entry_log", "created_at")
        return only(TableDump.dump(sql, "transaction_audit_log", AUDIT_COLUMNS, "id"), auditIds) +
            only(TableDump.dump(sql, "entry_log", ENTRY_LOG_COLUMNS, "id"), logIds)
    }

    /** Ids of [table]'s rows whose operation is `CREATE_REPORT` or whose [stamp] is the `CREATE_REPORT` row's. */
    private fun idsOf(
        table: String,
        stamp: String,
    ): Set<String> {
        val rows =
            TableDump
                .dump(sql, table, listOf("id", "operation", stamp), "id")
                .lines()
                .drop(1)
                .filter { it.isNotEmpty() }
                .map { it.split("|") }
        val closingStamps = rows.filter { it[1] == "CREATE_REPORT" }.map { it[2] }.toSet()
        return rows.filter { it[1] == "CREATE_REPORT" || it[2] in closingStamps }.map { it[0] }.toSet()
    }

    /** The header line of [dump] and its rows whose first column (the id) is in [ids]. */
    private fun only(
        dump: String,
        ids: Set<String>,
    ): String {
        val lines = dump.lines().filter { it.isNotEmpty() }
        return (listOf(lines.first()) + lines.drop(1).filter { it.substringBefore("|") in ids }).joinToString("\n", postfix = "\n")
    }

    /** Every Z-Bon read over the scenario's one closing, one JSON golden each. */
    private suspend fun reads(
        service: ZBonService,
        result: FiscalGoldenScenario.Result,
    ): Map<String, String> {
        val report = ZBonDto.ZBonResponseDto.serializer()
        val summary = ZBonDto.ZBonSummeryDto.serializer()
        val readiness = ZBonDto.ClosingReadinessDto.serializer()
        val reads = linkedMapOf<String, String>()
        reads["reads/getAllReports.json"] = json(ListSerializer(report), service.getAllReports())
        reads["reads/getReportsByDateRange.json"] =
            json(ListSerializer(report), service.getReportsByDateRange(LocalDateTime.parse("2026-03-01T00:00"), LocalDateTime.parse("2026-04-01T00:00")))
        reads["reads/getLatestReportByShop.json"] = json(report, checkNotNull(service.getLatestReportByShop()) { "no latest report" })
        reads["reads/getZBonHistory.json"] = json(ListSerializer(summary), service.getZBonHistory("2026-03-01", "2026-03-31"))
        reads["reads/getRecentReports.json"] = json(ListSerializer(summary), service.getRecentReports(10))
        reads["reads/getOpenPeriodTips.json"] = json(ListSerializer(ZBonDto.OpenPeriodTipDto.serializer()), service.getOpenPeriodTips())
        reads["reads/getClosingReadiness-till.json"] = json(readiness, service.getClosingReadiness(result.t1DeviceId))
        reads["reads/getClosingReadiness-admin-web.json"] = json(readiness, service.getClosingReadiness(ADMIN_WEB_DEVICE))
        reads["reads/getZBonPdfBytes.json"] = pdfRead(service, result.closing.id)
        return reads
    }

    /** `getZBonPdfBytes` as the stored Z-Bon report's id, whether the read returned exactly its file, and its N4 summary. */
    private suspend fun pdfRead(
        service: ZBonService,
        zBonId: Long,
    ): String {
        val storedIds =
            TableDump
                .dump(sql, "documents", listOf("id", "file_type"), "id")
                .lines()
                .drop(1)
                .filter { it.endsWith("|ZBON_REPORT") }
                .map { it.substringBefore("|").toLong() }
        val storedId = storedIds.single()
        val stored = GlobalContext.get().get<KassenbuchDocuments>().documentBytes(storedId)
        val returned = service.getZBonPdfBytes(zBonId)
        val text = Loader.loadPDF(returned).use { pdf -> pdf.numberOfPages to PDFTextStripper().getText(pdf) }
        val body =
            buildJsonObject {
                put("storedDocumentId", storedId)
                put("returnsTheStoredFile", returned.contentEquals(stored))
                put("pages", text.first)
                put("textSha256", sha256Hex(text.second.toByteArray(Charsets.UTF_8)))
            }
        return pretty(body)
    }

    // ── G2 ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `G2 the closing's table and session release matches the goldens`() {
        val tables = mutableMapOf<String, Long>()
        tippedDay(
            seedMore = {
                clock.at("2026-03-02T12:00")
                // T1: an abandoned session, its only line cancelled (`TestData.createOrderItemInSession`'s 5.00 line).
                val t1 = seed.tableWithSession("ZCT1")
                val vat = seed.defaultVatRates().first()
                val product = seed.product(seed.category("OIS Cat 1").id, "OIS Product 1", "OIS_P1", "5.0000")
                seed.orderItem(t1.sessionId, product.id, "5.00", vat, ItemStatus.CANCELLED)
                // T2: OCCUPIED, still pointing at a session that was completed.
                val t2 = seed.tableWithSession("ZCT2")
                seed.completeSession(t2.sessionId)
                // T3: RESERVED, no session. T4: FREE, untouched.
                val t3 = seed.table("ZCT3")
                seed.setTableStatus(t3, TableStatus.RESERVED)
                val t4 = seed.table("ZCT4")
                tables["T1"] = t1.tableId
                tables["T2"] = t2.tableId
                tables["T3"] = t3.id
                tables["T4"] = t4.id
            },
        ) { client, normalizer ->
            clock.at("2026-03-02T22:00")
            val openTips = GlobalContext.get().get<ZBonService>().getOpenPeriodTips()
            var closing: ZBonDto.ZBonResponseDto? = null
            val cards = cardsDuring { closing = fixture.close(client) }
            val zBonId = checkNotNull(closing).id

            val texts = linkedMapOf<String, String>()
            texts["tables/r_table.txt"] = TableDump.dump(sql, "r_table", listOf("table_id", "table_status", "current_table_session_id"), "table_id")
            texts["tables/table_session.txt"] =
                TableDump.dump(sql, "table_session", listOf("table_session_id", "completed", "end_time", "zbon_id"), "table_session_id")
            texts["tables/cards.json"] = cardsJson(cards)
            texts["reads/getOpenPeriodTips-open-period.json"] = json(ListSerializer(ZBonDto.OpenPeriodTipDto.serializer()), openTips)

            val normalized = texts.mapValues { (_, text) -> normalizer.normalize(text) }
            val landmarks: () -> Unit = {
                val t1Session = sql.rows("SELECT completed, zbon_id FROM table_session WHERE table_id = ?", tables.getValue("T1")).single()
                assertEquals(
                    listOf(true, zBonId),
                    listOf(t1Session["completed"].asDbBoolean(), (t1Session["zbon_id"] as Number?)?.toLong()),
                    "T1's abandoned session is completed into the closing",
                )
            }
            GoldenFiles.assertAll(normalized.map { (name, text) -> { GoldenFiles.assertText("$DIR/$name", text) } } + listOf(landmarks))
        }
    }

    /** Runs [call] with an SSE connection registered and returns the table-status cards it was sent, in order. */
    private suspend fun cardsDuring(call: suspend () -> Unit): List<NotificationDto.TableStatusUpdateDto> {
        val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
        NotificationHub.addSseConnection(connectionId = "zbon-closing-golden", employeeId = "zbon-closing-golden", outgoing = out)
        try {
            call()
        } finally {
            NotificationHub.removeConnection("zbon-closing-golden")
        }
        return buildList {
            while (true) {
                val frame = out.tryReceive().getOrNull() ?: break
                val message = (frame as? OutgoingFrame.Event)?.event?.message
                if (message is NotificationDto.TableStatusUpdateDto) add(message)
            }
        }
    }

    /** The cards as a JSON array, each without its wall-clock `timestamp` (which must be there, so a renamed key shows). */
    private fun cardsJson(cards: List<NotificationDto.TableStatusUpdateDto>): String {
        val elements =
            cards.map { card ->
                val fields = dtoJson.encodeToJsonElement(NotificationDto.TableStatusUpdateDto.serializer(), card).jsonObject
                check("timestamp" in fields) { "a table card without its timestamp: $fields" }
                JsonObject(fields - "timestamp")
            }
        return pretty(JsonArray(elements))
    }

    // ── G4 ──────────────────────────────────────────────────────────────────────────────────────

    /**
     * G4: every audit column of the rows a full closing writes, in-closing payout and settlement included, and of one
     * refused closing's row. The G2 day with the Tresor as the Geldtransit target; at 22:00 the closing of
     * `FiscalInClosingWriteGoldenTest` (anna 5.00 paid out in cash, ben 2.00 settled by bank/payroll, a 3.00 top-up,
     * counted 23.90); at 22:30 a second closing with nothing open, refused 400 `ZBON_NOTHING_TO_CLOSE`.
     * `in-closing/audit.txt` and `refused/audit.txt` are the `transaction_audit_log` rows each request added, then its
     * `entry_log` rows, by id, every column ([AUDIT_COLUMNS]). Every value is on the [GoldenClock] or fixed.
     */
    @Test
    fun `G4 the full closing's and a refused closing's audit rows match the goldens`() =
        tippedDay(routeToSafe = true) { client, normalizer ->
            clock.at("2026-03-02T22:00")
            val beforeClosing = lastIds()
            val closing = fixture.closeWith(client, fullClosingRequest())
            assertEquals(io.ktor.http.HttpStatusCode.Created, closing.status, closing.bodyAsText())
            val afterClosing = lastIds()
            clock.at("2026-03-02T22:30")
            val refused = fixture.closeWith(client, ZBonDto.CreateZBonRequestDto())
            assertEquals(io.ktor.http.HttpStatusCode.BadRequest, refused.status, refused.bodyAsText())
            val afterRefusal = lastIds()

            val texts = linkedMapOf<String, String>()
            texts["in-closing/audit.txt"] = auditBetween(beforeClosing, afterClosing)
            texts["refused/audit.txt"] = auditBetween(afterClosing, afterRefusal)

            val normalized = texts.mapValues { (_, text) -> normalizer.normalize(text) }
            val landmarks: () -> Unit = {
                val operations =
                    texts
                        .getValue("in-closing/audit.txt")
                        .lines()
                        .drop(1)
                        .filter { it.isNotEmpty() && it.first().isDigit() }
                listOf("|PAY_OUT_EMPLOYEE_TIP|", "|SETTLE_EMPLOYEE_TIP_BANK_PAYROLL|", "|CREATE_REPORT|").forEach { op ->
                    assertTrue(operations.any { op in it }, "the full closing's audit holds no $op row")
                }
                assertTrue("|CREATE_REPORT|" in texts.getValue("refused/audit.txt"), "the refusal writes its CREATE_REPORT row")
            }
            GoldenFiles.assertAll(normalized.map { (name, text) -> { GoldenFiles.assertText("$DIR/$name", text) } } + listOf(landmarks))
        }

    private fun fullClosingRequest() =
        ZBonDto.CreateZBonRequestDto(
            countedAmount = "23.90",
            tipPayouts =
                listOf(
                    ZBonDto.CreateTipPayoutRequestDto(employeeId = fixture.waiters.getValue("anna").toString(), amount = "5.00"),
                    ZBonDto.CreateTipPayoutRequestDto(
                        employeeId = fixture.waiters.getValue("ben").toString(),
                        amount = "2.00",
                        method = org.example.project.core.domain.enums.zBon.TipPayoutMethod.BANK_PAYROLL,
                    ),
                ),
            topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresorId, amount = "3.00"),
        )

    /** The highest `transaction_audit_log` and `entry_log` ids (0 when empty). */
    private fun lastIds(): Pair<Long, Long> = maxId("transaction_audit_log") to maxId("entry_log")

    private fun maxId(table: String): Long =
        TableDump
            .dump(sql, table, listOf("id"), "id")
            .lines()
            .drop(1)
            .filter { it.isNotEmpty() }
            .maxOfOrNull { it.toLong() } ?: 0L

    /** Every column of the audit rows with an id in (`from`, `to`], audit log then entry log. */
    private fun auditBetween(
        from: Pair<Long, Long>,
        to: Pair<Long, Long>,
    ): String {
        val auditIds = ((from.first + 1)..to.first).map { it.toString() }.toSet()
        val logIds = ((from.second + 1)..to.second).map { it.toString() }.toSet()
        val audit =
            TableDump.dump(sql, "transaction_audit_log", AUDIT_COLUMNS, "id") { column, value, row ->
                if (column == "metadata" && row["reason"] != "Success") withoutStackFrames(value) else value
            }
        return only(audit, auditIds) + only(TableDump.dump(sql, "entry_log", ENTRY_LOG_COLUMNS, "id"), logIds)
    }

    /**
     * A FAILED row's `metadata` with its `stack_trace_summary` cut after the first line (the exception's class and
     * message, which stay pinned) and the frames replaced by [STACK_FRAMES]. The frames name source lines and the
     * compiler's lambda classes of `ZBonServiceImpl` (`createReport$4$phase1$1$1 … ZBonServiceImpl.kt:504`), which every
     * later edit of the file moves without any change of behaviour. Fails when the field is not there, so a changed
     * shape shows instead of passing unmasked.
     */
    private fun withoutStackFrames(metadata: String): String {
        val match = STACK_TRACE_SUMMARY.find(metadata) ?: error("no stack_trace_summary in a FAILED row's metadata: $metadata")
        val summary = match.groups[1]!!
        return metadata.replaceRange(summary.range, summary.value.substringBefore("\\n") + "\\n" + STACK_FRAMES)
    }

    // ── G3 ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `G3 a Kassenbuch-only first closing matches the goldens`() =
        tippedDay(sales = emptyList(), fundBooks = false) { client, normalizer ->
            clock.at("2026-03-02T11:00")
            val admin = adminId()
            GlobalContext.get().get<KassenbuchService>().createEntry(
                admin,
                DEVICE,
                KassenbuchDto.CreateKassenbuchEntryRequestDto(
                    entryType = KassenbuchEntryType.PRIVATE_DEPOSIT,
                    lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = "40.00")),
                    belegtext = "Privateinlage Inhaber",
                    belegDatum = "02.03.2026",
                    documentId = receipt(admin),
                ),
            )
            clock.at("2026-03-02T22:00")
            val closing = fixture.close(client)

            val texts = linkedMapOf<String, String>()
            texts["kassenbuch-only/reply.json"] = json(ZBonDto.ZBonResponseDto.serializer(), closing)
            val dump = FiscalRowsGoldenTest.DUMPS.single { it.table == "zbon" }
            texts["kassenbuch-only/rows/zbon.txt"] = TableDump.dump(sql, dump.table, dump.columns, dump.orderBy, dump.cell(normalizer, docRoot))

            val normalized = texts.mapValues { (_, text) -> normalizer.normalize(text) }
            val landmarks: () -> Unit = {
                assertTrue(closing.startTime.endsWith("T00:00"), "the period starts at 00:00 of the entry's day: ${closing.startTime}")
            }
            GoldenFiles.assertAll(normalized.map { (name, text) -> { GoldenFiles.assertText("$DIR/$name", text) } } + listOf(landmarks))
        }

    /** A receipt as an upload leaves it: a file under the document root and its row. */
    private fun receipt(admin: String): Long {
        val name = "privateinlage.pdf"
        val bytes = "%PDF-1.4 $name".toByteArray()
        File(docRoot, "2026/03/$name").apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }
        return seed.document(
            NewDocument(
                filename = name,
                fileType = "RECEIPT",
                filePath = "2026/03/$name",
                fileSize = bytes.size.toLong(),
                uploadedAt = currentTimeStamp(),
                uploadedBy = java.util.UUID.fromString(admin),
                contentHash = "golden-$name",
            ),
        )
    }

    // ── the G2/G3 day ───────────────────────────────────────────────────────────────────────────

    private val clock = GoldenClock()
    private val device = RecordingTseDevice(clock, TseMode.NORMAL.name)
    private lateinit var db: TestDatabase
    private lateinit var seed: TestSeed
    private lateinit var fixture: SeededTippedDay
    private var tresorId = 0L

    private val overrides =
        module {
            single<TseSignProvider> { device }
            single<TseAdminProvider> { recordingTseAdmin(device, File(docRoot, "tse-export")) }
            single(createdAtStart = true) { TseSigningRetryService(get()) }
            single(createdAtStart = true) { TsePendingSweeper(get(), get(), get(), PendingSweepSources(get(), get(), get(), get())) }
        }

    /**
     * Shop 1 with a NORMAL/QUEUE TSE and the document root, then the fixture's day on 2026-03-02 ([sales] at 10:00),
     * the Ladenkasse funded 2.00 at 11:00 when [fundBooks], then [seedMore]; [block] runs on the application.
     */
    private fun tippedDay(
        sales: List<SeededTippedDay.Sale> = listOf(SeededTippedDay.Sale("anna", "5.00", byCard = true), SeededTippedDay.Sale("ben", "2.00")),
        fundBooks: Boolean = true,
        /** A Tresor funded 10.00 and set as the daily Geldtransit target (its id in [tresorId]). */
        routeToSafe: Boolean = false,
        seedMore: () -> Unit = {},
        block: suspend (HttpClient, GoldenNormalizer) -> Unit,
    ) {
        val runDate = LocalDate.now(ZoneId.systemDefault())
        val deviceCache = DeviceCacheState.takeAndReset()
        db = TestDb.newGoldenDatabase()
        try {
            seed = TestSeed(db.engine)
            sql = TestSql(db.dataSource)
            fixture = SeededTippedDay(seed, DEVICE, "ZCG")
            BootDefaults.seed(db.engine)
            testApp(setupData = {
                seedDay(sales, fundBooks, routeToSafe)
                seedMore()
            }, overrides = listOf(overrides), engine = { db.engine }) { client ->
                try {
                    block(client, GoldenNormalizer(docRoot.absolutePath, runDate))
                } finally {
                    restore()
                }
            }
        } finally {
            registerTimeProvider(TimeProvider.SYSTEM_DEFAULT)
            BillNumberTracker.clearAll()
            deviceCache.restore()
            if (::seed.isInitialized) seed.close()
            db.close()
        }
    }

    private fun seedDay(
        sales: List<SeededTippedDay.Sale>,
        fundBooks: Boolean,
        routeToSafe: Boolean,
    ) {
        registerTimeProvider(clock)
        clock.at("2026-03-02T08:00")
        seed.shop(ustIdNr = "DE123456789")
        runBlocking {
            ShopConfigurationManager.setTseConfig(
                TseConfigDto.TseConfig(mode = TseMode.NORMAL, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
            )
        }
        setDocumentStorage(docRoot.absolutePath)
        clock.at("2026-03-02T10:00")
        fixture.seed(sales)
        // The fixture creates a shop of its own; only shop 1 is read, so the second is removed again.
        seed.deleteShopsExcept(1L)
        clock.at("2026-03-02T11:00")
        if (fundBooks) fixture.fund(null, "2.00")
        if (routeToSafe) {
            tresorId = fixture.routeTakingsToSafe()
            fixture.fund(tresorId, "10.00")
        }
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    private fun setDocumentStorage(path: String) {
        seed.setting(1L, ConfigKey.DOCUMENT_STORAGE_CONFIG, JsonObject(mapOf("path" to JsonPrimitive(path))), "fiscal golden")
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    /** Puts back what the process-wide configuration cache holds, while this test's database still exists. */
    private suspend fun restore() {
        ShopConfigurationManager.setTseConfig(
            TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
        )
        fixture.stopRoutingToSafe()
        seed.deleteSetting(1L, ConfigKey.DOCUMENT_STORAGE_CONFIG)
        ShopConfigurationManager.refreshConfiguration()
    }

    private fun adminId(): String = seed.employeeByUsername("admin").id.toString()

    // ── text ────────────────────────────────────────────────────────────────────────────────────

    private fun <T> json(
        serializer: KSerializer<T>,
        value: T,
    ): String = pretty(dtoJson.encodeToJsonElement(serializer, value))

    private fun pretty(element: JsonElement): String = prettyJson.encodeToString(JsonElement.serializer(), element) + "\n"

    private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val DIR = "zbon-closing"
        const val DEVICE = "zbon-closing-device"

        /** A back-office browser's device id: no registered till, so the readiness read names its problem. */
        const val ADMIN_WEB_DEVICE = "admin-web-zbon-golden"

        val dtoJson = Json { encodeDefaults = true }
        val prettyJson = Json { prettyPrint = true }

        /** The `transaction_audit_log` columns the audit writer sets, as `FiscalKassenbuchWriteGoldenTest` dumps them. */
        val AUDIT_COLUMNS =
            listOf(
                "id",
                "transaction_id",
                "employee_id",
                "employee_number",
                "authorization_type",
                "authorizing_manager_id",
                "authorizing_manager_name",
                "operation",
                "entity_type",
                "entity_id",
                "entity_name",
                "before_state",
                "after_state",
                "changes_summary",
                "device_id",
                "ip_address",
                "reason",
                "amount_impact",
                "currency_code",
                "metadata",
                "timestamp",
                "fiscal_record_id",
                "trace_id",
                "created_at",
            )

        /** What [withoutStackFrames] writes in place of a FAILED row's stack frames. */
        const val STACK_FRAMES = "<stack frames>"

        /** The JSON string value of `stack_trace_summary` inside an audit row's `metadata`. */
        val STACK_TRACE_SUMMARY = Regex("\"stack_trace_summary\": \"((?:[^\"\\\\]|\\\\.)*)\"")

        val ENTRY_LOG_COLUMNS = listOf("id", "type", "operation", "entity_id", "entity_name", "message", "employee_id", "created_at")
    }
}
