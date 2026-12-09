package org.example.project.testutils.seed.zbon

import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.db.DatabaseEngine
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.document.data.service.KassenbuchDocumentsImpl
import org.example.project.features.fiscalgolden.GoldenClock
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.zBon.data.service.ClosingEigenbelegForecast
import org.example.project.features.zBon.data.service.ClosingEigenbelegForecaster
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.rawSetting
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.TimeProvider
import org.example.project.utils.formatter.registerTimeProvider
import org.koin.core.module.Module
import org.koin.dsl.module
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * `testutils.ClosingForecastHarness` on TestDb (step 5 S4m), the seams the Z-Bon closing's forecast and bind tests
 * install over the production graph:
 * - [docs], the production `KassenbuchDocuments` that notes every Eigenbeleg rendered and recorded, and whether a
 *   transaction was open at that moment (asked of the engine the services run on); [SpyDocuments.beforeRender] runs
 *   first in every render;
 * - the production `ClosingEigenbelegForecaster` whose every forecast (pre-check and bind alike) is noted in
 *   [forecasts], passed through [adjust] and then [onForecast].
 *
 * The day ([seedDay]): the first shop, the shop clock a [GoldenClock], the document storage under [docRoot], and the
 * sales, float and Tresor a case asks for through [ClosingTippedDay]. [db] is this run's database, open while [run]
 * runs. A twin rather than an edit of the shared harness (the parallel-safety rule); its reads are [TestDbScope.sql]
 * ([scalar], [count], [maxId], [idsAbove]) instead of the harness's Exposed statements.
 */
class ClosingForecastRig(
    val deviceId: String,
    private val prefix: String,
) {
    val clock = GoldenClock()
    val docs = SpyDocuments()
    val forecasts: MutableList<ClosingEigenbelegForecast> = CopyOnWriteArrayList()

    lateinit var db: TestDbScope
        private set

    /** The day's fixture on [db]. */
    val fixture: ClosingTippedDay by lazy { ClosingTippedDay(db.seed, deviceId, prefix) }

    /** Applied to every forecast, the identity unless a case swaps it. */
    @Volatile var adjust: (ClosingEigenbelegForecast) -> ClosingEigenbelegForecast = { it }

    /** Runs after every forecast was noted (the n-th, counted from 1). */
    @Volatile var onForecast: ((Int) -> Unit)? = null

    lateinit var docRoot: File

    val koinModule: Module =
        module {
            single<KassenbuchDocuments> {
                docs.also {
                    it.engine = get()
                    it.delegate = KassenbuchDocumentsImpl(get(), get(), get(), get())
                }
            }
            single<ClosingEigenbelegForecaster> {
                object : ClosingEigenbelegForecaster(get(), get(), get(), get(), get(), get(), get(), get(), get()) {
                    override fun adjusted(forecast: ClosingEigenbelegForecast): ClosingEigenbelegForecast {
                        val adjusted = adjust(forecast)
                        forecasts += adjusted
                        onForecast?.invoke(forecasts.size)
                        return adjusted
                    }
                }
            }
        }

    /** A test app over [koinModule] (and [extra]) on the day [seed] builds; restores the clock and the config after. */
    fun run(
        seed: ClosingForecastRig.() -> Unit,
        extra: List<Module> = emptyList(),
        block: suspend (HttpClient) -> Unit,
    ) {
        try {
            testDbApp(setupData = {
                db = it
                registerTimeProvider(clock)
                clock.at("2026-03-02T08:00")
                it.seed.shop()
                setDocumentStorage(docRoot.absolutePath)
                clock.at("2026-03-02T10:00")
                seed()
                clock.at("2026-03-02T12:00")
                runBlocking { ShopConfigurationManager.refreshConfiguration() }
            }, overrides = listOf(koinModule) + extra) { client, _ ->
                try {
                    clock.at("2026-03-02T22:00")
                    block(client)
                } finally {
                    fixture.stopRoutingToSafe()
                    clearDocumentStorage()
                }
            }
        } finally {
            registerTimeProvider(TimeProvider.SYSTEM_DEFAULT)
            BillNumberTracker.clearAll()
        }
    }

    /** The day: [sales] through the fixture, only the first shop kept, the Ladenkasse funded with [float]. */
    fun seedDay(
        sales: List<SeededTippedDay.Sale>,
        float: String? = "2.00",
    ) {
        val first = db.seed.firstShop().shopId
        fixture.seed(sales)
        // The fixture creates a shop of its own; only the first is read, so the second is removed again.
        db.seed.deleteShopsExcept(first)
        clock.at("2026-03-02T11:00")
        float?.let { fixture.fund(null, it) }
    }

    fun cash(
        waiter: String,
        amount: String,
    ) = ZBonDto.CreateTipPayoutRequestDto(employeeId = fixture.waiters.getValue(waiter).toString(), amount = amount)

    fun bank(
        waiter: String,
        amount: String,
    ) = ZBonDto.CreateTipPayoutRequestDto(
        employeeId = fixture.waiters.getValue(waiter).toString(),
        amount = amount,
        method = TipPayoutMethod.BANK_PAYROLL,
    )

    /** The Eigenbelege of the forecasts that bound (a pre-check and its bind returned the same contents). */
    fun contentsOf(forecast: ClosingEigenbelegForecast): List<EigenbelegContent> =
        (forecast as? ClosingEigenbelegForecast.Contents)?.contents ?: error("not a Contents forecast: $forecast")

    /** `201`, or `<status> <code>: <detail>` of a refusal. */
    suspend fun reply(response: HttpResponse): String {
        if (response.status == HttpStatusCode.Created) return "201"
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        return "${response.status.value} ${body["code"]?.jsonPrimitive?.content}: ${body["detail"]?.jsonPrimitive?.content}"
    }

    /** The files under the document root. */
    fun files(): Int = docRoot.walk().count { it.isFile }

    /** `SELECT <expression>` as text, committed rows only. */
    fun scalar(sql: String): String? = db.sql.strings(sql).first()

    fun count(from: String): Int = db.sql.long("SELECT COUNT(*) FROM $from").toInt()

    fun maxId(
        table: String,
        id: String = "id",
    ): Long = db.sql.long("SELECT COALESCE(MAX($id), 0) FROM $table")

    /** The ids of [table] above [after], ascending. */
    fun idsAbove(
        table: String,
        after: Long,
        id: String = "id",
    ): List<Long> = db.sql.longs("SELECT $id FROM $table WHERE $id > $after ORDER BY $id")

    /** The document storage setting as the H2 harness upserted it: raw, without the configuration contributors. */
    private fun setDocumentStorage(path: String) {
        val json = JsonObject(mapOf("path" to JsonPrimitive(path))).toString()
        db.seed.rawSetting(db.seed.firstShop().shopId, ConfigKey.DOCUMENT_STORAGE_CONFIG, json)
    }

    private suspend fun clearDocumentStorage() {
        db.sql.longs("SELECT shop_id FROM shop_configuration WHERE \"key\" = ?", ConfigKey.DOCUMENT_STORAGE_CONFIG.key).forEach {
            db.seed.deleteSetting(it, ConfigKey.DOCUMENT_STORAGE_CONFIG)
        }
        ShopConfigurationManager.refreshConfiguration()
    }

    /**
     * The production [KassenbuchDocuments] ([delegate]) that notes each Eigenbeleg rendered ([rendered]) and recorded
     * ([recorded]), and in [violations] every render inside a transaction and every record outside one — asked of
     * [engine]'s transactor, the engine the closing runs on. The port has no combined render-and-record call, so no
     * writer can render inside its transaction.
     */
    class SpyDocuments : KassenbuchDocuments {
        lateinit var delegate: KassenbuchDocuments
        lateinit var engine: DatabaseEngine
        val renders = AtomicInteger()
        val rendered: MutableList<EigenbelegContent> = CopyOnWriteArrayList()
        val recorded: MutableList<EigenbelegContent> = CopyOnWriteArrayList()
        val violations: MutableList<String> = CopyOnWriteArrayList()

        /** Runs first in the n-th render (counted from 1), with no transaction open. */
        @Volatile var beforeRender: (suspend (Int) -> Unit)? = null

        override suspend fun renderEigenbeleg(content: EigenbelegContent): RenderedEigenbeleg {
            if (engine.transactor.isInTransaction()) violations += "render ${content.belegNr} in a transaction"
            val n = renders.incrementAndGet()
            beforeRender?.invoke(n)
            rendered += content
            return delegate.renderEigenbeleg(content)
        }

        override fun recordEigenbeleg(rendered: RenderedEigenbeleg): Long {
            if (!engine.transactor.isInTransaction()) violations += "record ${rendered.content.belegNr} outside a transaction"
            recorded += rendered.content
            return delegate.recordEigenbeleg(rendered)
        }

        override suspend fun renderZBonReport(zBon: ZBonDto.ZBonResponseDto) = delegate.renderZBonReport(zBon)

        override fun recordZBonReport(
            rendered: org.example.project.features.kassenbuch.domain.models.RenderedDocument,
            employeeId: UUID,
            kassenbuchHeaderId: Long?,
        ): Long = delegate.recordZBonReport(rendered, employeeId, kassenbuchHeaderId)

        override suspend fun copyDocument(
            sourceDocumentId: Long,
            copiedBy: UUID,
        ): Long = delegate.copyDocument(sourceDocumentId, copiedBy)

        override suspend fun documentBytes(documentId: Long): ByteArray = delegate.documentBytes(documentId)

        override fun documentExists(documentId: Long): Boolean = delegate.documentExists(documentId)

        override fun linkedDocumentOf(documentId: Long?) = delegate.linkedDocumentOf(documentId)

        override fun storedZBonReportId(linkedDocumentIds: List<Long>): Long? = delegate.storedZBonReportId(linkedDocumentIds)

        override fun zBonReportPdf(zBon: ZBonDto.ZBonResponseDto): ByteArray = delegate.zBonReportPdf(zBon)

        override fun kassenmeldungPdf(data: org.example.project.core.domain.dto.setup.ShopConfigurationDto.KassenMeldungResponseDto): ByteArray =
            delegate.kassenmeldungPdf(data)
    }
}
