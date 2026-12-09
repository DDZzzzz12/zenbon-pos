package org.example.project.features.fiscalgolden

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.features.tse.data.service.PendingSweepSources
import org.example.project.features.tse.data.service.TseDeviceInfoCache
import org.example.project.features.tse.data.service.TsePendingSweeper
import org.example.project.features.tse.data.service.TseSigningRetryService
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.service.TseSigningQueueService
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.TestDatabase
import org.example.project.testutils.TestDb
import org.example.project.testutils.seed.BootDefaults
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.testApp
import org.example.project.utils.TestOnlyApi
import org.example.project.utils.formatter.TimeProvider
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.registerTimeProvider
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The TSE failure day the `resign` golden is taken over: every way a Vorgang's signing can be
 * interrupted between the device's start and its finish, and what the signer, the queue and the
 * sweeper make of it. Steps R1–R16 of the fiscal slice-2 plan, Task 1, all on 2026-03-05 on one
 * fiscal till ([DEVICE_ID]/[CLIENT_ID]) through the production services and routes on the scenario's own
 * `TestDb` database (embedded Postgres; boot defaults by [BootDefaults], rows through [TestSeed]):
 *
 * - R2/R3 a finish refused, then resumed on the same TANR by the queue;
 * - R4/R5 a finish whose reply is lost, then refused as not open: superseded, explained, re-signed;
 * - R6/R7 a Kassenbuch Einlage whose finish is refused, then a restart: the device identity is
 *   unknown, so the resumed TANR is superseded and the entry re-signed;
 * - R8 an order whose finish is answered for a foreign TANR: superseded and re-signed live;
 * - R9 a cancellation batch whose finish is refused, then signed by the queue;
 * - R10 a sale whose finish is refused, then the device switches to SIMULATION: superseded, quick-signed;
 * - R11 a sale whose queue row is lost: swept, then resumed;
 * - R12 a sale whose queue row was left PROCESSING by a dead worker: the lease is claimed, then resumed;
 * - R13 a sale whose Nachsignierung an operator abandons;
 * - R14 a sale whose only retry is refused by the device: FAILED, that attempt counted (`retry_count` 1 of 1);
 * - R15 a sale whose queued finish reaches the device but whose reply is lost (a non-final retry:
 *   `retry_count` 1 and `TSE_POSSIBLE_DOUBLE_SIGN`), then the device reports the TANR closed:
 *   superseded and re-signed;
 * - R16 a sale whose queue row a live worker holds PROCESSING since 5 minutes ago: not claimed.
 *
 * Only the device is replaced ([FaultingTseDevice] over a [RecordingTseDevice]); the two background
 * TSE workers are built but never started, so the queue and the sweeper run when a step says.
 *
 * Every time input is on the [GoldenClock], the shop clock (follow-up 5): the sweeper's grace cutoff
 * (R11), the queue's lease check (`TseSigningQueueServiceImpl.canAttempt`, R12, R16), the repository's
 * lease filter and `next_retry_at`. `next_retry_at` stays out of the golden, as before.
 */
class ResignGoldenScenario {
    /** What the scenario built, for the goldens and the landmarks. */
    class Result(
        val device: FaultingTseDevice,
        val adminEmployeeId: String,
        /** The reference id of each step's Vorgang, by its label (A–I sales, `KB`, `ORDER`, `CANCEL`). */
        val references: Map<String, String>,
        /** How many bills R11's sweep enqueued. */
        val swept: Int,
        /** J's queue row after its first queue attempt (R15), column → value as [TableDump] wrote it. */
        val jAfterLostReply: Map<String, String>,
        /** Plain reads of the scenario's database, for the goldens and landmarks; the database is dropped after the block. */
        val sql: TestSql,
    )

    private val clock = GoldenClock()
    private val recording = RecordingTseDevice(clock, TseMode.NORMAL.name)
    private val device = FaultingTseDevice(recording)
    private val references = linkedMapOf<String, String>()
    private var documentCounter = 0

    private lateinit var db: TestDatabase
    private lateinit var seed: TestSeed
    private lateinit var sql: TestSql

    private val overrides =
        module {
            single<TseSignProvider> { device }
            // Built, as in production, but never started: the scenario runs the queue and the sweeper itself.
            single(createdAtStart = true) { TseSigningRetryService(get()) }
            single(createdAtStart = true) { TsePendingSweeper(get(), get(), get(), PendingSweepSources(get(), get(), get(), get())) }
        }

    fun app(block: suspend (HttpClient, Result) -> Unit) {
        val deviceCache = DeviceCacheState.takeAndReset()
        db = TestDb.newGoldenDatabase()
        try {
            seed = TestSeed(db.engine)
            sql = TestSql(db.dataSource)
            BootDefaults.seed(db.engine)
            testApp(
                setupData = {
                    registerTimeProvider(clock)
                    try {
                        seedDay()
                    } catch (failure: Throwable) {
                        runCatching { runBlocking { restoreSharedState() } }.exceptionOrNull()?.let(failure::addSuppressed)
                        throw failure
                    }
                },
                overrides = listOf(overrides),
                engine = { db.engine },
            ) { client ->
                try {
                    block(client, run(client))
                } finally {
                    restoreSharedState()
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

    // ── R1: seed ────────────────────────────────────────────────────────────────────────────────

    private fun seedDay() {
        clock.at("2026-03-05T08:00")
        seed.shop(ustIdNr = "DE123456789")
        runBlocking {
            ShopConfigurationManager.setTseConfig(
                TseConfigDto.TseConfig(mode = TseMode.NORMAL, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
            )
        }
        seed.defaultVatRates()
        seed.vat("C", "Zero", "0.0000")
        seed.admin(employeeNumber = "RSGN_ADM", username = "admin")
        seed.paymentType(CASH, isCash = true)
        SeededTippedDay.fiscalTerminal(seed, deviceId = DEVICE_ID, clientId = CLIENT_ID)
        seed.fiscalBook(1L)
        val category = seed.category("RSGN")
        seed.product(category.id, "RSGN Essen", MAIN_PRODUCT, "10.0000")
        seed.product(category.id, "RSGN Getränk", DRINK_PRODUCT, "3.0000")
        seed.table(TABLE)
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    // ── R2–R16 ──────────────────────────────────────────────────────────────────────────────────

    @OptIn(TestOnlyApi::class)
    private suspend fun run(client: HttpClient): Result {
        val koin = GlobalContext.get()
        val queue = koin.get<TseSigningQueueService>()
        val adminId = adminEmployeeId()

        // R2: a sale whose finish the device refuses; the STARTED row stays, the bill is queued.
        clock.at("2026-03-05T09:00")
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_CONNECTION_FAILED))
        references["A"] = sale(adminId, "RSGN_A")
        // R3: the queue resumes the same TANR.
        clock.at("2026-03-05T09:10")
        queue.processBatch(ignoreBackoff = true)

        // R4: a sale whose finish reached the device but whose reply was lost.
        clock.at("2026-03-05T10:00")
        device.arm(FINISH, Fault.LoseReply(PosErrorCode.TSE_COMMUNICATION_TIMEOUT))
        references["B"] = sale(adminId, "RSGN_B")
        // R5: the device says the TANR is not open any more: supersede, explanation, re-sign.
        clock.at("2026-03-05T10:10")
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_TRANSACTION_NOT_OPEN))
        queue.processBatch(ignoreBackoff = true)

        // R6: a Kassenbuch Einlage whose finish is refused, then the process restarts.
        clock.at("2026-03-05T11:00")
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_CONNECTION_FAILED))
        references["KB"] = einlage(adminId)
        TseDeviceInfoCache.forgetSerialForTests()
        // R7: nothing identified the device since the restart: supersede and re-sign; the header is linked.
        clock.at("2026-03-05T11:10")
        queue.processBatch(ignoreBackoff = true)

        // R8: an order on the table whose finish is answered for a foreign TANR: superseded, re-signed live.
        clock.at("2026-03-05T12:00")
        val token = TestAuthHelper.loginAs(client, "admin", deviceId = DEVICE_ID)
        val tableId = seed.tableByNumber(TABLE).id
        device.arm(FINISH, Fault.AnswerForeign)
        val order =
            """{"tableInfoId":0,"tableId":$tableId,"orderItems":[""" +
                """{"productId":${productId(MAIN_PRODUCT)},"unitPrice":"10.00","quantity":1},""" +
                """{"productId":${productId(DRINK_PRODUCT)},"unitPrice":"3.00","quantity":1}]}"""
        post(client, token, "/api/orders", order, HttpStatusCode.Created)
        references["ORDER"] = sql.long("SELECT max(id) FROM t_order").toString()

        // R9: one line of that order is cancelled; its finish is refused, the queue signs the batch.
        clock.at("2026-03-05T12:30")
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_CONNECTION_FAILED))
        val drinkItem =
            sql.long(
                "SELECT i.id FROM t_order_item i JOIN product p ON p.id = i.product_id " +
                    "WHERE i.table_session_id = (SELECT current_table_session_id FROM r_table WHERE table_id = ?) AND p.product_number = ?",
                tableId,
                DRINK_PRODUCT,
            )
        post(client, token, "/api/items/cancel/$tableId", """{"itemIds":[$drinkItem],"reason":"Falsch erfasst"}""", HttpStatusCode.OK)
        references["CANCEL"] = sql.string("SELECT batch_id FROM cancellation")!!
        clock.at("2026-03-05T12:40")
        queue.processBatch(ignoreBackoff = true)

        // R10: a sale whose finish is refused; the device then runs in SIMULATION: supersede, quickSign.
        clock.at("2026-03-05T13:00")
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_CONNECTION_FAILED))
        references["E"] = sale(adminId, "RSGN_E")
        device.mode = TseMode.SIMULATION.name
        clock.at("2026-03-05T13:10")
        queue.processBatch(ignoreBackoff = true)
        device.mode = TseMode.NORMAL.name

        // R11: a sale whose finish is refused, then its queue row is lost; the sweeper re-queues it.
        clock.at("2026-03-05T14:00")
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_CONNECTION_FAILED))
        val f = sale(adminId, "RSGN_F")
        references["F"] = f
        seed.rows.delete("tse_signing_queue", billQueueRow(f))
        // The grace period (10 minutes, strictly before) has passed one minute after 14:10.
        clock.at("2026-03-05T14:11")
        val swept = koin.get<TsePendingSweeper>().sweep()
        queue.processBatch(ignoreBackoff = true)

        // R12: a sale whose queue row a dead worker left PROCESSING since 14:00; the lease has expired.
        clock.at("2026-03-05T15:00")
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_CONNECTION_FAILED))
        val g = sale(adminId, "RSGN_G")
        references["G"] = g
        seed.rows.update(
            "tse_signing_queue",
            mapOf("signing_status" to TseSigningStatus.PROCESSING, "last_attempt_at" to LocalDateTime.parse("2026-03-05T14:00")),
            billQueueRow(g),
        )
        clock.at("2026-03-05T15:30")
        queue.processBatch(ignoreBackoff = true)

        // R13: a sale whose finish is refused; an operator abandons its Nachsignierung.
        clock.at("2026-03-05T16:00")
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_CONNECTION_FAILED))
        val h = sale(adminId, "RSGN_H")
        references["H"] = h
        queue.cancelEntry(queueEntryOf(h), adminId, "Gerät defekt")

        // R14: a sale whose finish is refused, allowed one attempt, which the device refuses too: FAILED. The refusal
        // must reach the device: an attempt that never does (TSE_CONNECTION_FAILED) is not counted (B6(a)).
        clock.at("2026-03-05T17:00")
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_CONNECTION_FAILED))
        val i = sale(adminId, "RSGN_I")
        references["I"] = i
        seed.rows.update("tse_signing_queue", mapOf("max_retries" to 1), billQueueRow(i))
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_TRANSACTION_FINISH_FAILED))
        queue.processBatch(ignoreBackoff = true)

        // R15: a sale whose finish is refused. The queue's finish then reaches the device but the reply is
        // lost (a retry, not the last); the next attempt is told the TANR is no longer open, as a real TSE
        // answers for a TANR it already closed: superseded, re-signed under a new TANR.
        clock.at("2026-03-05T18:00")
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_CONNECTION_FAILED))
        val j = sale(adminId, "RSGN_J")
        references["J"] = j
        clock.at("2026-03-05T18:10")
        device.arm(FINISH, Fault.LoseReply(PosErrorCode.TSE_COMMUNICATION_TIMEOUT))
        queue.processBatch(ignoreBackoff = true)
        val jAfterLostReply = queueRow(j)
        clock.at("2026-03-05T18:20")
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_TRANSACTION_NOT_OPEN))
        queue.processBatch(ignoreBackoff = true)

        // R16: a sale whose finish is refused; a live worker holds its queue row PROCESSING since 19:00.
        // At 19:05 the lease (15 minutes) has not expired, so the batch leaves it alone and calls no device.
        clock.at("2026-03-05T19:00")
        device.arm(FINISH, Fault.Refuse(PosErrorCode.TSE_CONNECTION_FAILED))
        val k = sale(adminId, "RSGN_K")
        references["K"] = k
        seed.rows.update(
            "tse_signing_queue",
            mapOf("signing_status" to TseSigningStatus.PROCESSING, "last_attempt_at" to LocalDateTime.parse("2026-03-05T19:00")),
            billQueueRow(k),
        )
        clock.at("2026-03-05T19:05")
        queue.processBatch(ignoreBackoff = true)

        assertEquals(emptyMap(), device.pendingFaults(), "every armed fault was used: ${device.log()}")
        return Result(device, adminId, references.toMap(), swept, jAfterLostReply, sql)
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────

    /**
     * A 10.00 cash sale on the till through [BillService], closed by [employeeId], on a table of its own
     * (as `FiscalGoldenScenario.tillSale`), so the order table of R8 stays open; returns the bill id.
     */
    private suspend fun sale(
        employeeId: String,
        tableNumber: String,
    ): String {
        val session = seed.tableWithSession(tableNumber, owner = UUID.fromString(employeeId))
        val vat19 = seed.defaultVatRates().first()
        val itemId = seed.orderItem(session.sessionId, productId(MAIN_PRODUCT), "10.00", vat19)
        val cash = seed.paymentTypeByName(CASH).id
        val bill =
            GlobalContext.get().get<BillService>().createBill(
                employeeId = employeeId,
                deviceId = DEVICE_ID,
                request =
                    BillDto.CreateBillRequestDto(
                        tableSessionId = session.sessionId,
                        orderItems = listOf(itemId),
                        billAmount = "10.00",
                        tips = "0.00",
                        payments = listOf(PaymentDto.PaymentRequest(amount = "10.00", paymentTypeId = cash)),
                    ),
            )
        seed.completeAndFree(session)
        return bill.billId.toString()
    }

    /** The Einlage of R6: 30.00 into the fiscal book with a stored receipt; returns the header id. */
    private suspend fun einlage(adminId: String): String {
        val request =
            KassenbuchDto.CreateKassenbuchEntryRequestDto(
                entryType = KassenbuchEntryType.CASH_DEPOSIT,
                lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = "30.00")),
                belegtext = "Wechselgeld",
                belegDatum = "05.03.2026",
                documentId = storedReceipt(),
            )
        val created = GlobalContext.get().get<KassenbuchService>().createEntry(adminId, DEVICE_ID, request)
        return created.entries
            .single()
            .id
            .toString()
    }

    /** A receipt row as an upload leaves it; the Kassenbuch checks only that the row exists. */
    private fun storedReceipt(): Long {
        documentCounter += 1
        val name = "resign-beleg-$documentCounter.pdf"
        return seed.document(
            NewDocument(
                filename = name,
                fileType = "RECEIPT",
                filePath = "2026/03/$name",
                fileSize = 0L,
                uploadedAt = currentTimeStamp(),
                uploadedBy = seed.employeeByUsername("admin").id,
                contentHash = "resign-$name",
                mediaType = "application/pdf",
            ),
        )
    }

    /** The queue row of bill [billId], column → value, read through [TableDump] (NULL is `∅`). */
    private fun queueRow(billId: String): Map<String, String> {
        val columns = listOf("id", "reference_id", "entity_type", "signing_status", "retry_count", "last_error_code")
        return TableDump
            .dump(sql, "tse_signing_queue", columns, "id")
            .lines()
            .drop(1)
            .filter { it.isNotEmpty() }
            .map { line -> columns.zip(line.split("|")).toMap() }
            .single { it["entity_type"] == "BILL" && it["reference_id"] == billId }
    }

    private fun queueEntryOf(billId: String): Long =
        sql.long("SELECT id FROM tse_signing_queue WHERE reference_id = ? AND entity_type = ?", billId, TseEntityType.BILL)

    /** The queue row of bill [billId], as a [org.example.project.testutils.seed.TestRowWriter] condition. */
    private fun billQueueRow(billId: String): Map<String, Any?> = mapOf("reference_id" to billId, "entity_type" to TseEntityType.BILL)

    private suspend fun post(
        client: HttpClient,
        token: String,
        path: String,
        json: String,
        expected: HttpStatusCode,
    ) {
        val response =
            client.post(path) {
                bearerAuth(token)
                setBody(TextContent(json, ContentType.Application.Json))
            }
        assertEquals(expected, response.status, "$path: ${response.bodyAsText()}")
    }

    private fun productId(number: String): Long = seed.productByNumber(number).id

    private fun adminEmployeeId(): String = seed.employeeByUsername("admin").id.toString()

    /** Puts back what `ShopConfigurationManager` and the device cache hold process-wide. */
    private suspend fun restoreSharedState() {
        try {
            ShopConfigurationManager.setTseConfig(
                TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
            )
            ShopConfigurationManager.refreshConfiguration()
        } finally {
            BillNumberTracker.clearAll()
            TseDeviceInfoCache.forgetSerialForTests()
        }
    }

    companion object {
        const val DEVICE_ID = "resign-device"
        const val CLIENT_ID = "RSGN-1"
        private const val FINISH = "finishTransaction"
        private const val CASH = "Cash_RSGN"
        private const val TABLE = "RSGN_ORD"
        private const val MAIN_PRODUCT = "RSGN_P"
        private const val DRINK_PRODUCT = "RSGN_D"
    }
}
