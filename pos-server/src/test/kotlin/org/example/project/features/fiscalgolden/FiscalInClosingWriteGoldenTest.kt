package org.example.project.features.fiscalgolden

import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.tse.data.service.PendingSweepSources
import org.example.project.features.tse.data.service.TsePendingSweeper
import org.example.project.features.tse.data.service.TseSigningRetryService
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.testutils.TestDatabase
import org.example.project.testutils.TestDb
import org.example.project.testutils.seed.BootDefaults
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.testApp
import org.example.project.utils.formatter.TimeProvider
import org.example.project.utils.formatter.registerTimeProvider
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.io.File
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.assertEquals

/**
 * The `kassenbuch-writes/in-closing` goldens: what the Kassenbuch writers inside a Z-Bon closing leave,
 * on the start code of their move to records. One tipped day ([SeededTippedDay]) on a [GoldenClock],
 * with the TSE replaced by the [RecordingTseDevice] exactly as [FiscalGoldenScenario] installs it
 * (NORMAL mode, the two background TSE workers built but never started):
 *
 * - anna 20.00 + 5.00 tip by card, ben 20.00 + 2.00 tip in cash, on 2026-03-02;
 * - the Ladenkasse funded 2.00, a Tresor funded 10.00 and set as the daily Geldtransit target;
 * - at 22:00 the closing with an in-closing cash payout to anna (5.00), a bank/payroll settlement for
 *   ben (2.00), a 3.00 top-up from the Tresor and a counted amount of 23.90: the expectation read just
 *   before the closing (24.00) minus 0.10. The closing's own Soll counts the top-up and the payout
 *   (2.00 + 22.00 + 3.00 − 5.00 = 22.00), so base books the count as a CASH_SURPLUS of +1.90. The
 *   closing books, in order, the aggregate, the top-up, the payout, that surplus and the Geldtransit.
 *
 * Goldens: the closing's reply (`reply.json`, parsed and pretty-printed), the rows of the written
 * tables (`rows/<table>.txt`, the columns of [FiscalRowsGoldenTest.DUMPS]), the device calls the
 * closing made (`device-calls.txt`) and the arguments of every Eigenbeleg it recorded
 * (`eigenbelege.txt`, [RecordingKassenbuchDocuments]). N1 and N2 on every text, N6 on the `documents`
 * dump only. The day runs on its own `TestDb` database (embedded Postgres; boot defaults by [BootDefaults],
 * rows through [TestSeed]), dropped when the test ends.
 */
@Tag("testdb")
class FiscalInClosingWriteGoldenTest {
    @TempDir
    lateinit var docRoot: File

    private val clock = GoldenClock()
    private val device = RecordingTseDevice(clock, TseMode.NORMAL.name)
    private lateinit var db: TestDatabase
    private lateinit var seed: TestSeed
    private lateinit var sql: TestSql
    private lateinit var fixture: SeededTippedDay
    private var tresorId = 0L
    private val eigenbelege = RecordingKassenbuchDocuments()

    private val overrides =
        module {
            single<TseSignProvider> { device }
            single<TseAdminProvider> { recordingTseAdmin(device, File(docRoot, "tse-export")) }
            single(createdAtStart = true) { TseSigningRetryService(get()) }
            single(createdAtStart = true) { TsePendingSweeper(get(), get(), get(), PendingSweepSources(get(), get(), get(), get())) }
        }

    @Test
    fun `in-closing writes match the goldens`() {
        val runDate = LocalDate.now(ZoneId.systemDefault())
        val deviceCache = DeviceCacheState.takeAndReset()
        db = TestDb.newGoldenDatabase()
        try {
            seed = TestSeed(db.engine)
            sql = TestSql(db.dataSource)
            fixture = SeededTippedDay(seed, DEVICE, "INC")
            BootDefaults.seed(db.engine)
            testApp(setupData = { seedDay() }, overrides = listOf(overrides, eigenbelege.koinModule()), engine = { db.engine }) { client ->
                try {
                    clock.at("2026-03-02T22:00")
                    val expected =
                        BigDecimal(
                            GlobalContext
                                .get()
                                .get<KassenbuchService>()
                                .getCashCountExpectation()
                                .expectedCash,
                        )
                    val callsBefore = device.calls().size
                    val response = fixture.closeWith(client, closingRequest(expected.subtract(BigDecimal("0.10"))))
                    val body = response.bodyAsText()
                    assertEquals(HttpStatusCode.Created, response.status, "the closing was refused: $body")

                    val normalizer = GoldenNormalizer(docRoot.absolutePath, runDate)
                    val texts = linkedMapOf<String, String>()
                    texts["reply.json"] = prettyJson.encodeToString(JsonElement.serializer(), Json.parseToJsonElement(body)) + "\n"
                    TABLES.forEach { table ->
                        val dump = FiscalRowsGoldenTest.DUMPS.single { it.table == table }
                        texts["rows/$table.txt"] = TableDump.dump(sql, dump.table, dump.columns, dump.orderBy, dump.cell(normalizer, docRoot))
                    }
                    texts["device-calls.txt"] =
                        device
                            .log()
                            .lines()
                            .drop(callsBefore)
                            .joinToString("\n")
                    texts["eigenbelege.txt"] = eigenbelege.log()

                    val normalized = texts.mapValues { (_, text) -> normalizer.normalize(text) }
                    GoldenFiles.assertAll(normalized.map { (name, text) -> { GoldenFiles.assertText("$DIR/$name", text) } })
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

    private fun closingRequest(counted: BigDecimal) =
        ZBonDto.CreateZBonRequestDto(
            countedAmount = counted.toPlainString(),
            tipPayouts =
                listOf(
                    ZBonDto.CreateTipPayoutRequestDto(employeeId = waiter("anna"), amount = "5.00"),
                    ZBonDto.CreateTipPayoutRequestDto(employeeId = waiter("ben"), amount = "2.00", method = TipPayoutMethod.BANK_PAYROLL),
                ),
            topUp = ZBonDto.ClosingTopUpRequestDto(fromCashBookId = tresorId, amount = "3.00"),
        )

    private fun waiter(key: String) = fixture.waiters.getValue(key).toString()

    /** As [FiscalGoldenScenario] seeds: shop 1 and its NORMAL/QUEUE TSE configuration first, then the day. */
    private fun seedDay() {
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
        fixture.seed(listOf(SeededTippedDay.Sale("anna", "5.00", byCard = true), SeededTippedDay.Sale("ben", "2.00")))
        // The fixture creates a shop of its own; only shop 1 is read, so the second is removed again.
        seed.deleteShopsExcept(1L)
        clock.at("2026-03-02T11:00")
        fixture.fund(null, "2.00")
        tresorId = fixture.routeTakingsToSafe()
        fixture.fund(tresorId, "10.00")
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

    private companion object {
        const val DEVICE = "in-closing-device"
        const val DIR = "kassenbuch-writes/in-closing"

        /** The tables the in-closing writers touch, plus the closing's own rows. */
        val TABLES =
            listOf(
                "kassenbuch_header",
                "kassenbuch_line_item",
                "documents",
                "employee_tip_payout",
                "cash_book_close",
                "tse_transaction",
                "tse_signing_queue",
                "zbon",
                "employee_zbon_summary",
            )

        val prettyJson = Json { prettyPrint = true }
    }
}
