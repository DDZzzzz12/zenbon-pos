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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.kassenbuch.domain.service.CashBookCloseService
import org.example.project.features.kassenbuch.domain.service.CashBookTransferService
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.tse.data.service.PendingSweepSources
import org.example.project.features.tse.data.service.TseDeviceInfoCache
import org.example.project.features.tse.data.service.TsePendingSweeper
import org.example.project.features.tse.data.service.TseSigningRetryService
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.service.TseSigningQueueService
import org.example.project.features.voucher.data.service.VoucherNumberTracker
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.TestDatabase
import org.example.project.testutils.TestDb
import org.example.project.testutils.seed.BootDefaults
import org.example.project.testutils.seed.SeededBillSales
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.testApp
import org.example.project.utils.TestOnlyApi
import org.example.project.utils.formatter.TimeProvider
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.registerTimeProvider
import org.koin.core.context.GlobalContext
import org.koin.core.module.Module
import org.koin.dsl.module
import java.io.File
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The fiscal business day every fiscal golden is taken over: two tills, sales, Storno,
 * Zahlartwechsel, voucher, Pfand, tips, training, a table-service order with one cancelled line, Kassenbuch entries past Beleg 10, a correction, a
 * drawer count, a Geldtransit, a TSE outage with a queued and a stranded Vorgang, the Z-Bon with its
 * Geldtransit to the safe, a tip payout, the next day's entry and the safe's monthly close.
 *
 * Every step runs at a fixed time of the [GoldenClock] and through the production services or routes
 * on a test application whose repositories run on the scenario's own `TestDb` database (embedded
 * Postgres, step 5 S4a): its rows are seeded after the boot defaults ([BootDefaults]) through the
 * repositories ([TestSeed]), and read back through [TestSql]. Only the TSE device ([RecordingTseDevice])
 * and its admin side ([RecordingTseAdmin]) are replaced, and the two background TSE workers are built but
 * never started, so the queue and the sweeper run exactly when the scenario says. [app] hands the client
 * and the [Result] to its block at `2026-03-04T08:00`, when the reads and exports are taken; the database
 * is dropped when the block returns.
 *
 * One input is not on the [GoldenClock]: `TsePendingSweeper.sweep` takes its 10-minute grace cutoff
 * from the wall clock (`currentInstant()`). The stranded sale of step 7 qualifies only because the real
 * date is later than 2026-03-02; on a machine whose clock is earlier the sweeper would skip it.
 */
class FiscalGoldenScenario(
    private val docRoot: File,
    /** What the TSE answers as its mode: `NORMAL` signs start → finish, `SIMULATION` one-shot. */
    private val tseMode: String = TseMode.NORMAL.name,
    /** Koin modules loaded after the scenario's own, e.g. a recording `KassenbuchDocuments`; none by default. */
    private val extraOverrides: List<Module> = emptyList(),
) {
    /** What the scenario built and what its block reads the goldens against. */
    class Result(
        val device: RecordingTseDevice,
        val admin: RecordingTseAdmin,
        val clock: GoldenClock,
        val adminEmployeeId: String,
        val t1DeviceId: String,
        val t1ClientId: String,
        val t2DeviceId: String,
        val t2ClientId: String,
        val ladenkasseId: Long,
        val tresorId: Long,
        val closing: ZBonDto.ZBonResponseDto,
        /** The device calls made before the TSE came back (step 8). */
        val callsBeforeRecovery: Int,
        /** processData of the Kassenbuch Einlage queued during the outage. */
        val queuedEinlageData: String,
        /** processData of the stranded sale the sweeper re-queued. */
        val sweptSaleData: String,
        /**
         * The wall-clock date (system zone) the run started on. Generated PDFs are named and filed by
         * the wall clock, not the [GoldenClock] (`PdfFileStore.write`'s `now`); golden rule N6 masks it.
         */
        val runDate: LocalDate,
        /**
         * The wall-clock time (system zone) the run started at. The DATEV exports stamp their own
         * creation with the wall clock; golden rule N7 masks a stamp between this and the time it is checked.
         */
        val runStart: LocalDateTime,
        /** The scenario's database: its engine runs the app, its data source serves [sql]. Dropped after the block. */
        val db: TestDatabase,
        /** Fixtures on [db] for what a golden adds after the day (through the repositories). */
        val seed: TestSeed,
        /** Plain reads of [db] for the dumps and landmarks. */
        val sql: TestSql,
    )

    private val clock = GoldenClock()
    private val device = RecordingTseDevice(clock, tseMode)
    private val admin = recordingTseAdmin(device, File(docRoot, "tse-export"))
    private var tresorId = 0L
    private val pfand = mutableMapOf<String, Long>()
    private var documentCounter = 0
    private var runDate: LocalDate = LocalDate.now(ZoneId.systemDefault())
    private var runStart: LocalDateTime = LocalDateTime.now(ZoneId.systemDefault())

    private lateinit var db: TestDatabase
    private lateinit var seed: TestSeed
    private lateinit var sql: TestSql
    private lateinit var fixture: SeededTippedDay
    private lateinit var bills: SeededBillSales

    private val overrides =
        module {
            single<TseSignProvider> { device }
            single<TseAdminProvider> { admin }
            // Built, as in production, but never started: the scenario runs the queue and the sweeper itself.
            single(createdAtStart = true) { TseSigningRetryService(get()) }
            single(createdAtStart = true) { TsePendingSweeper(get(), get(), get(), PendingSweepSources(get(), get(), get(), get())) }
        }

    fun app(block: suspend (HttpClient, Result) -> Unit) {
        runStart = LocalDateTime.now(ZoneId.systemDefault())
        runDate = runStart.toLocalDate()
        val deviceCache = DeviceCacheState.takeAndReset()
        db = TestDb.newGoldenDatabase()
        try {
            seed = TestSeed(db.engine)
            sql = TestSql(db.dataSource)
            fixture = SeededTippedDay(seed, T1_DEVICE, "GOLD")
            bills = SeededBillSales(seed, T2_DEVICE)
            // What initDB seeds before the H2 suite's setupData ran: first, on the wall clock.
            BootDefaults.seed(db.engine)
            testApp(
                setupData = {
                    registerTimeProvider(clock)
                    restoringOnFailure({ runBlocking { restoreSharedState() } }) { seedDay() }
                },
                overrides = listOf(overrides) + extraOverrides,
                engine = { db.engine },
            ) { client ->
                restoringOnFailure({ restoreSharedState() }) {
                    val result = run(client)
                    clock.at("2026-03-04T08:00")
                    block(client, result)
                }
                restoreSharedState()
            }
        } finally {
            registerTimeProvider(TimeProvider.SYSTEM_DEFAULT)
            BillNumberTracker.clearAll()
            deviceCache.restore()
            if (::seed.isInitialized) seed.close()
            db.close()
        }
    }

    /**
     * Runs [body]; if it throws, runs [restore] too and rethrows the original failure, with any
     * failure of [restore] attached as suppressed so neither is lost.
     */
    private inline fun <T> restoringOnFailure(
        restore: () -> Unit,
        body: () -> T,
    ): T =
        try {
            body()
        } catch (failure: Throwable) {
            try {
                restore()
            } catch (restoreFailure: Throwable) {
                failure.addSuppressed(restoreFailure)
            }
            throw failure
        }

    // ── step 1: seed ────────────────────────────────────────────────────────────────────────────

    private fun seedDay() {
        clock.at("2026-03-02T08:00")
        // Shop id 1 is the shop every fiscal service reads; created before the fixture's so the TSE
        // configuration (stored per shop) exists before the fixture's two tipped sales are signed.
        seed.shop(ustIdNr = "DE123456789")
        runBlocking {
            ShopConfigurationManager.setTseConfig(
                TseConfigDto.TseConfig(mode = TseMode.NORMAL, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
            )
        }
        seed.defaultVatRates()
        seed.vat("C", "Zero", "0.0000")
        SeededTippedDay.fiscalTerminal(seed, deviceId = T1_DEVICE, clientId = T1_CLIENT)
        SeededTippedDay.fiscalTerminal(seed, deviceId = T2_DEVICE, clientId = T2_CLIENT)
        setDocumentStorage(docRoot.absolutePath)

        fixture.seed(listOf(SeededTippedDay.Sale("anna", "3.00"), SeededTippedDay.Sale("bert", "2.00", byCard = true)))
        // The fixture creates a shop of its own; only shop 1 is read, so the second is removed again.
        seed.deleteShopsExcept(1L)
        seed.paymentType("Gutschein_GOLD", isCash = false, isVoucher = true)

        val category = seed.category("GOLD Pfand")
        val drink = seed.product(category.id, "GOLD Cola", "GOLD_COLA", "2.0000")
        val deposit = seed.product(category.id, "GOLD Pfand Einweg", "GOLD_PF25", "0.2500")
        val empties = seed.product(category.id, "GOLD Leergut Einweg", "GOLD_LG15", "-0.1500")
        // No repository writes the legacy deposit flags; the Pfand golden needs them set.
        seed.rows.update("product", mapOf("is_deposit" to true), mapOf("id" to deposit.id))
        seed.rows.update("product", mapOf("is_deposit_return" to true), mapOf("id" to empties.id))
        pfand["drink"] = drink.id
        pfand["deposit"] = deposit.id
        pfand["empties"] = empties.id

        seedVoucherSale()

        tresorId = fixture.routeTakingsToSafe()
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    /**
     * What the counter voucher sale of step 3 needs, as `VoucherSaleFixture` seeds it: the `VOUCHER`
     * category with the `VOU` article (type VOUCHER, VAT class `C`), the virtual `VOUCHER` table, and
     * `VOUCHER_CONFIG.enabled` stored on shop 1 (its provisioning finds the article by that category).
     */
    private fun seedVoucherSale() {
        val category = seed.category("VOUCHER")
        seed.table(tableNumber = "VOUCHER", seats = 0, locationTypeId = WellKnownLocationTypes.VOUCHER)
        seed.product(categoryId = category.id, name = "Gutschein", productNumber = "VOU", price = "0.0000", productType = ProductType.VOUCHER)
        // Through the configuration repository with its contributors, as the setting route writes it.
        seed.setting(
            1L,
            ConfigKey.VOUCHER_CONFIG,
            """{"enabled":true,"sources":[{"type":"INTERNAL","name":"Internal System Vouchers",""" +
                """"enabled":true,"description":"POS vouchers"}]}""",
        )
    }

    // ── steps 2–10 ──────────────────────────────────────────────────────────────────────────────

    @OptIn(TestOnlyApi::class)
    private suspend fun run(client: HttpClient): Result {
        val kassenbuch = GlobalContext.get().get<KassenbuchService>()
        val adminId = adminEmployeeId()

        // 2: the morning float.
        clock.at("2026-03-02T09:00")
        kassenbuch.createEntry(adminId, T1_DEVICE, entry(KassenbuchEntryType.CASH_DEPOSIT, "Wechselgeld", line("200.00", "0")))

        // 3: the second till's day.
        clock.at("2026-03-02T10:00")
        bills.mixedSale(client)
        bills.resetCurrency()
        clock.at("2026-03-02T10:30")
        bills.voucherSale(client)
        // A Mehrzweckgutschein sold at the counter of the second till (30.00 cash).
        clock.at("2026-03-02T10:45")
        voucherSale(client)
        clock.at("2026-03-02T11:00")
        val tipSale = bills.employeeTipSale(client)
        clock.at("2026-03-02T11:15")
        bills.storno(client, tipSale)
        // The sale's lines carry no order, so the Storno re-opens the session but copies nothing back.
        clock.at("2026-03-02T11:30")
        val cardSale = bills.cardSale(client)
        clock.at("2026-03-02T12:00")
        bills.rebookToCashWithTip(client, cardSale)

        // 3b: table service on the first till through the order API: the order opens the table,
        // one of its two lines is cancelled, the other is billed from the order line.
        clock.at("2026-03-02T12:30")
        tableService(client)

        clock.at("2026-03-02T13:00")
        bills.trainingSale(client)

        // 4: a Pfand sale on the first till.
        clock.at("2026-03-02T13:30")
        tillSale(
            adminId,
            "GOLDPF",
            listOf(pfand.getValue("drink") to "2.00", pfand.getValue("deposit") to "0.25", pfand.getValue("empties") to "-0.15"),
            "2.10",
        )

        // 5: eight more Kassenbuch entries, so beleg_nr passes 9 -> 10 -> 11.
        val entries =
            listOf(
                entry(KassenbuchEntryType.CASH_EXPENSE, "Büromaterial", line("11.90", "19")),
                entry(KassenbuchEntryType.CASH_WITHDRAWAL, "Bankeinzahlung", line("20.00", "0")),
                entry(KassenbuchEntryType.CASH_DEPOSIT, "Wechselgeld nachgelegt", line("30.00", "0")),
                entry(KassenbuchEntryType.PRIVATE_WITHDRAWAL, "Privatentnahme Inhaber", line("10.00", "0"), line("5.00", "0")),
                entry(KassenbuchEntryType.CASH_EXPENSE, "Reinigungsmittel und Kaffee", line("11.90", "19"), line("5.35", "7")),
                entry(KassenbuchEntryType.PRIVATE_DEPOSIT, "Privateinlage Inhaber", line("40.00", "0")),
                entry(KassenbuchEntryType.CASH_WITHDRAWAL, "Bankeinzahlung", line("15.00", "0")),
                entry(KassenbuchEntryType.CASH_DEPOSIT, "Wechselgeld nachgelegt", line("25.00", "0")),
            )
        entries.forEachIndexed { index, request ->
            clock.at("2026-03-02T%02d:%02d".format(14 + index / 4, (index % 4) * 15))
            kassenbuch.createEntry(adminId, T1_DEVICE, request)
        }

        // 6: correction of entry 3, a drawer count 0.40 short, a Geldtransit to the safe.
        clock.at("2026-03-02T16:10")
        kassenbuch.createCorrection(
            adminId,
            T1_DEVICE,
            headerIdOfEntry(3),
            KassenbuchDto.CorrectEntryRequestDto(
                reason = "Betrag falsch erfasst",
                correctedEntry = entry(KassenbuchEntryType.CASH_WITHDRAWAL, "Bankeinzahlung", line("25.00", "0")).copy(documentId = null),
            ),
        )
        clock.at("2026-03-02T16:20")
        val expected = BigDecimal(kassenbuch.getCashCountExpectation().expectedCash)
        kassenbuch.recordCashCount(adminId, T1_DEVICE, KassenbuchDto.CashCountRequestDto(expected.subtract(BigDecimal("0.40")).toPlainString()))
        clock.at("2026-03-02T16:40")
        val ladenkasseId = sql.longs("SELECT id FROM cash_book WHERE is_fiscal ORDER BY id").first()
        GlobalContext.get().get<CashBookTransferService>().createTransfer(
            adminId,
            T1_DEVICE,
            CashBookDto.CreateTransferRequestDto(ladenkasseId, tresorId, "50.00", today(), note = "Abschöpfung"),
        )

        // 7: the TSE is unreachable; an Einlage and a sale are queued, then the sale's queue row is
        // lost (a crash between commit and enqueue).
        clock.at("2026-03-02T17:00")
        device.up = false
        kassenbuch.createEntry(adminId, T1_DEVICE, entry(KassenbuchEntryType.CASH_DEPOSIT, "Wechselgeld Abend", line("20.00", "0")))
        val strandedBill = tillSale(adminId, "GOLDOUT", listOf(fixtureProductId() to "20.00"), "20.00")
        seed.rows.delete("tse_signing_queue", mapOf("reference_id" to strandedBill.toString(), "entity_type" to TseEntityType.BILL))

        // 8: the TSE is back; the sweeper re-queues the stranded sale and the queue is worked off.
        clock.at("2026-03-02T18:00")
        device.up = true
        val callsBeforeRecovery = device.calls().size
        GlobalContext.get().get<TsePendingSweeper>().sweep()
        val queued = queuedData()
        GlobalContext.get().get<TseSigningQueueService>().processBatch(ignoreBackoff = true)

        // 9: the closing.
        clock.at("2026-03-02T22:00")
        val closing = fixture.close(client)

        // 10: the next day's float, a tip payout from the closing, and the safe's close for the day before.
        clock.at("2026-03-03T09:00")
        kassenbuch.createEntry(adminId, T1_DEVICE, entry(KassenbuchEntryType.CASH_DEPOSIT, "Wechselgeld", line("50.00", "0")))
        // The tip payout from the closing (step 6 in the plan): it needs the closing's id, and the
        // closing moved the drawer's cash to the safe, so it is paid from the next day's float.
        clock.at("2026-03-03T09:10")
        kassenbuch.payOutEmployeeTip(
            adminId,
            T1_DEVICE,
            closing.id,
            ZBonDto.CreateTipPayoutRequestDto(employeeId = fixture.waiters.getValue("anna").toString(), amount = "3.00"),
        )

        clock.at("2026-03-03T09:30")
        val closes = GlobalContext.get().get<CashBookCloseService>()
        closes.close(adminId, tresorId, BigDecimal(closes.preview(tresorId).bookBalance))

        return Result(
            device = device,
            admin = admin,
            clock = clock,
            adminEmployeeId = adminId,
            t1DeviceId = T1_DEVICE,
            t1ClientId = T1_CLIENT,
            t2DeviceId = T2_DEVICE,
            t2ClientId = T2_CLIENT,
            ladenkasseId = ladenkasseId,
            tresorId = tresorId,
            closing = closing,
            callsBeforeRecovery = callsBeforeRecovery,
            queuedEinlageData = queued.getValue(TseEntityType.KASSENBUCH),
            sweptSaleData = queued.getValue(TseEntityType.BILL),
            runDate = runDate,
            runStart = runStart,
            db = db,
            seed = seed,
            sql = sql,
        )
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────

    /**
     * The table-service flow of step 3b on T1, all as `admin` through the routes the till calls:
     * `POST /api/orders` opens table `GOLDORD` with a cola (2.00) and the fixture product (20.00),
     * `POST /api/items/cancel/{tableId}` cancels the cola, `POST /api/v1/bills` pays the 20.00 line in cash.
     */
    private suspend fun tableService(client: HttpClient) {
        val token = TestAuthHelper.loginAs(client, "admin", deviceId = T1_DEVICE)
        val tableId = seed.table("GOLDORD").id
        val cola = pfand.getValue("drink")
        val main = fixtureProductId()
        val order =
            """{"tableInfoId":0,"tableId":$tableId,"orderItems":[""" +
                """{"productId":$cola,"unitPrice":"2.00","quantity":1},{"productId":$main,"unitPrice":"20.00","quantity":1}]}"""
        postExpecting(client, token, "/api/orders", order, HttpStatusCode.Created)

        val sessionId = sql.long("SELECT current_table_session_id FROM r_table WHERE table_id = ?", tableId)
        val items =
            sql
                .rows("SELECT product_id, id FROM t_order_item WHERE table_session_id = ?", sessionId)
                .associate { (it.getValue("product_id") as Number).toLong() to (it.getValue("id") as Number).toLong() }
        postExpecting(
            client,
            token,
            "/api/items/cancel/$tableId",
            """{"itemIds":[${items.getValue(cola)}],"reason":"Falscher Artikel erfasst"}""",
            HttpStatusCode.OK,
        )

        val cash = cashPaymentTypeId()
        val bill =
            """{"tableSessionId":$sessionId,"orderItems":[${items.getValue(main)}],"billAmount":"20.00","tips":"0.00",""" +
                """"payments":[{"amount":"20.00","paymentTypeId":$cash}]}"""
        postExpecting(client, token, "/api/v1/bills", bill, HttpStatusCode.Created)
    }

    /** The counter voucher sale of step 3 on T2: `POST /api/vouchers` without a session, as `admin`. */
    private suspend fun voucherSale(client: HttpClient) {
        val token = TestAuthHelper.loginAs(client, "admin", deviceId = T2_DEVICE)
        val request = """{"sessionId":null,"originalValue":"30.00","paymentTypeId":${cashPaymentTypeId()}}"""
        postExpecting(client, token, "/api/vouchers", request, HttpStatusCode.Created)
    }

    private suspend fun postExpecting(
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

    private fun cashPaymentTypeId(): Long = seed.paymentTypeByName("Cash_GOLD").id

    /** A bill on the first till through [BillService], closed by [employeeId], paid [paid] in cash; returns its id. */
    private suspend fun tillSale(
        employeeId: String,
        tableNumber: String,
        lines: List<Pair<Long, String>>,
        paid: String,
    ): Long {
        val session = seed.tableWithSession(tableNumber, owner = UUID.fromString(employeeId))
        val vat19 = seed.defaultVatRates().first()
        val itemIds = lines.map { (productId, price) -> seed.orderItem(session.sessionId, productId, price, vat19) }
        val cash = cashPaymentTypeId()
        val bill =
            GlobalContext.get().get<BillService>().createBill(
                employeeId = employeeId,
                deviceId = T1_DEVICE,
                request =
                    BillDto.CreateBillRequestDto(
                        tableSessionId = session.sessionId,
                        orderItems = itemIds,
                        billAmount = paid,
                        tips = "0.00",
                        payments = listOf(PaymentDto.PaymentRequest(amount = paid, paymentTypeId = cash)),
                    ),
            )
        seed.completeAndFree(session)
        return bill.billId
    }

    /** A manual Kassenbuch entry on the fiscal book with a freshly stored receipt. */
    private fun entry(
        type: KassenbuchEntryType,
        text: String,
        vararg lines: KassenbuchDto.EntryLineDto,
    ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
        entryType = type,
        lines = lines.toList(),
        belegtext = text,
        belegDatum = today(),
        documentId = storedReceipt(),
    )

    private fun line(
        amount: String,
        vatRate: String,
    ) = KassenbuchDto.EntryLineDto(vatRate = vatRate, amount = amount)

    /** A receipt as an upload leaves it: a file under the document root plus its row. */
    private fun storedReceipt(): Long {
        documentCounter += 1
        val name = "beleg-$documentCounter.pdf"
        val relative = "2026/03/$name"
        val bytes = "%PDF-1.4 $name".toByteArray()
        File(docRoot, relative).apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }
        return seed.document(
            NewDocument(
                filename = name,
                fileType = "RECEIPT",
                filePath = relative,
                fileSize = bytes.size.toLong(),
                uploadedAt = currentTimeStamp(),
                uploadedBy = UUID.fromString(adminEmployeeId()),
                contentHash = "golden-$name",
                mediaType = "application/pdf",
            ),
        )
    }

    /** The header id of the [n]-th Kassenbuch entry booked on the fiscal book (1-based, by id). */
    private fun headerIdOfEntry(n: Int): Long =
        sql
            .longs("SELECT h.id FROM kassenbuch_header h JOIN cash_book b ON b.id = h.cash_book_id WHERE b.is_fiscal ORDER BY h.id")
            .elementAt(n - 1)

    /** processData of every queue row, by entity type; exactly one row per type is expected. */
    private fun queuedData(): Map<TseEntityType, String> {
        val rows =
            sql.rows("SELECT entity_type, process_data FROM tse_signing_queue").map {
                TseEntityType.valueOf(it.getValue("entity_type") as String) to it.getValue("process_data") as String
            }
        assertEquals(listOf(TseEntityType.BILL, TseEntityType.KASSENBUCH), rows.map { it.first }.sorted(), "queue before recovery: $rows")
        return rows.toMap()
    }

    private fun fixtureProductId(): Long = seed.productByNumber("GOLD_P").id

    private fun adminEmployeeId(): String = seed.employeeByUsername("admin").id.toString()

    @Suppress("DEPRECATION")
    private fun today(): String = currentTimeStamp().date.let { "%02d.%02d.%04d".format(it.dayOfMonth, it.monthNumber, it.year) }

    private fun setDocumentStorage(path: String) {
        seed.setting(1L, ConfigKey.DOCUMENT_STORAGE_CONFIG, JsonObject(mapOf("path" to JsonPrimitive(path))), "fiscal golden")
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    /**
     * Puts back what `ShopConfigurationManager` caches process-wide, while this test's database still
     * exists. Every step runs even when an earlier one fails; the failures are then rethrown together,
     * so a broken restore fails the test instead of leaking into the next class.
     */
    private suspend fun restoreSharedState() {
        val failures = mutableListOf<Throwable>()

        suspend fun attempt(step: suspend () -> Unit) {
            try {
                step()
            } catch (e: Throwable) {
                failures += e
            }
        }
        attempt {
            ShopConfigurationManager.setTseConfig(
                TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
            )
        }
        attempt { fixture.stopRoutingToSafe() }
        attempt { seed.deleteSetting(1L, ConfigKey.DOCUMENT_STORAGE_CONFIG) }
        attempt { seed.deleteSetting(1L, ConfigKey.VOUCHER_CONFIG) }
        attempt { BillNumberTracker.clearAll() }
        // Initialised by the voucher sale (it needs the running application's cleanup service), so cleared only here.
        attempt { VoucherNumberTracker.clearAll() }
        attempt { ShopConfigurationManager.refreshConfiguration() }
        TseDeviceInfoCache.forgetSerialForTests()
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw IllegalStateException("restoring the shared state after the fiscal golden scenario failed", first)
        }
    }

    companion object {
        const val T1_DEVICE = "golden-device-1"
        const val T1_CLIENT = "GOLD-1"
        const val T2_DEVICE = "bill-payload-device"

        /** The till client of `BillPayloadScenarios` (private there): its helpers log in on [T2_DEVICE]. */
        const val T2_CLIENT = "TERM-BSC"
    }
}
