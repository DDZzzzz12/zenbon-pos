package org.example.project.features.dsfinvk

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonPrimitive
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseExportArchiveOrigin
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.dsfinvk.data.service.DsfinvkExportServiceImpl
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.tse.data.repository.TseExportArchiveRepositoryImpl
import org.example.project.features.tse.domain.models.TseExportArchiveRecord
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.TseTarFixture
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.rawSetting
import org.example.project.testutils.seed.tableSession
import org.example.project.testutils.testJson
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What `generateExport`, `validateExportData` and `getExportStatistics` answer on the start code of
 * the fiscal slice-6 move (H2), for every refusal and failure the package goldens do not reach:
 * the answer (code and status), how often the device's `exportFull` ran, and what is left on disk.
 *
 * The device is a recording [TseAdminProvider] whose `exportFull` writes a temp TAR into [deviceDir]
 * and answers with its path, or fails, or suspends until the caller is cancelled ([deviceCalls]
 * counts every call).
 *
 * O8/O8b are FLIPPED by the slice's move of the export onto `Transactor` (overview Decision 7, slice-6 Task 13): a
 * request cancelled during the device export now ends with the [CancellationException], logs no ERROR and builds no
 * ZIP, with or without `allowMissingTseTar`. On the start code the `catch (e: Exception)` arms caught the
 * cancellation: O8 answered 503 `TSE_UNREACHABLE`, and O8b continued WITHOUT the TAR, built the package for a caller
 * that was gone and then answered 500 `INTERNAL_ERROR`.
 */
@Tag("testdb")
@DisplayName("DSFinV-K export — outcomes of refusals, device failures and cancellation (start code)")
class DsfinvkExportOutcomeCharacterisationTest {
    private lateinit var db: FiscalTestDb

    private val serialA = "AB".repeat(32)

    @TempDir
    lateinit var deviceDir: File

    @TempDir
    lateinit var archiveDir: File

    private var deviceCalls = 0
    private var lastDeviceFile: File? = null

    private val serviceLogger = LoggerFactory.getLogger(DsfinvkExportServiceImpl::class.java) as Logger
    private lateinit var logs: ListAppender<ILoggingEvent>

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
        logs = ListAppender<ILoggingEvent>().also { it.start() }
        serviceLogger.addAppender(logs)
    }

    @AfterEach
    fun teardown() {
        serviceLogger.detachAppender(logs)
        db.close()
    }

    // ── refusals before the device ───────────────────────────────────────────────────────────────

    @Test
    fun `O1 no closing in range answers 404 RESOURCE_NOT_FOUND and never calls the device`() {
        db.seed.admin()
        db.seed.shop()

        val ex = assertFailsWith<PosException> { export(deviceAnswering(tarCovering(11L))) }

        assertEquals(PosErrorCode.RESOURCE_NOT_FOUND to HttpStatusCode.NotFound, ex.code to ex.httpStatus)
        assertEquals("DSFinV-K export found no data in range $START..$END", ex.message)
        assertEquals(0, deviceCalls)
    }

    @Test
    fun `O2 a closing without tax id answers 422 and never calls the device`() {
        seedSignedClosing(shopTaxNumber = null)

        val ex = assertFailsWith<PosException> { export(deviceAnswering(tarCovering(11L))) }

        assertEquals(PosErrorCode.VALIDATION_FAILED to HttpStatusCode.UnprocessableEntity, ex.code to ex.httpStatus)
        assertTrue(ex.message!!.contains("neither is present for Z_NR 1"), ex.message)
        assertEquals(0, deviceCalls)
    }

    @Test
    fun `O3 an undecodable Kassenmeldung config answers 500 and never calls the device`() {
        val shop = seedSignedClosing()
        storeKassenMeldungConfig(shop, JsonPrimitive("{not valid json"))

        val ex = assertFailsWith<PosException> { export(deviceAnswering(tarCovering(11L))) }

        assertEquals(PosErrorCode.INTERNAL_ERROR to HttpStatusCode.InternalServerError, ex.code to ex.httpStatus)
        assertTrue(ex.message!!.startsWith("DSFinV-K file generation failed: KASSEN_MELDUNG_CONFIG exists but cannot be decoded"), ex.message)
        assertEquals(0, deviceCalls)
    }

    @Test
    fun `O4 a serial with a slash answers 500 and never calls the device`() {
        val shop = seedSignedClosing()
        storeKassenMeldungConfig(shop, testJson.parseToJsonElement("""{"kasseSeriennr":"POS/1"}"""))

        val ex = assertFailsWith<PosException> { export(deviceAnswering(tarCovering(11L))) }

        assertEquals(PosErrorCode.INTERNAL_ERROR to HttpStatusCode.InternalServerError, ex.code to ex.httpStatus)
        assertTrue(ex.message!!.startsWith("DSFinV-K file generation failed: KASSE_SERIENNR 'POS/1' contains a '/' or '_'"), ex.message)
        assertEquals(0, deviceCalls)
    }

    // ── the device export ───────────────────────────────────────────────────────────────────────

    @Test
    fun `O5 a failed device export answers 503 TSE_UNREACHABLE`() {
        seedSignedClosing()

        val ex = assertFailsWith<PosException> { export(deviceFailing()) }

        assertEquals(PosErrorCode.TSE_UNREACHABLE to HttpStatusCode.ServiceUnavailable, ex.code to ex.httpStatus)
        assertTrue(ex.message!!.startsWith("TSE TAR export unavailable: TSE TAR export failed: device gone"), ex.message)
        assertEquals(1, deviceCalls)
    }

    @Test
    fun `O5b a failed device export with allowMissingTseTar ships the package without a TAR entry`() {
        seedSignedClosing()

        val zip = export(deviceFailing(), allowMissingTseTar = true)

        val names = zipNames(zip)
        assertTrue(names.none { it.endsWith(".tar") }, "TAR entries: $names")
        assertTrue("dsfinvk/transactions.csv" in names, "the CSVs are shipped: $names")
        assertEquals(1, deviceCalls)
    }

    @Test
    fun `O6 a TAR that does not cover a signed TANR answers 409 TSE_EXPORT_INCOMPLETE`() {
        seedSignedClosing(tanr = 11L)

        val ex = assertFailsWith<PosException> { export(deviceAnswering(tarCovering(12L))) }

        assertEquals(PosErrorCode.TSE_EXPORT_INCOMPLETE to HttpStatusCode.Conflict, ex.code to ex.httpStatus)
        assertTrue(ex.message!!.contains(serialA), ex.message)
        assertTrue(ex.message!!.contains("1 of 1 signed transaction(s) missing (TANR 11–11)"), ex.message)
        assertEquals(1, deviceCalls)
        // The device's temp file is deleted when it is read, before the coverage check refuses.
        assertFalse(assertNotNull(lastDeviceFile).exists(), "the refused export left the device's temp TAR behind")
    }

    @Test
    fun `O6b a registered archive covers the TANR and is shipped after the device TAR`() {
        seedSignedClosing(tanr = 11L, extraSignedTanr = 12L)
        val archive = TseTarFixture.tar(listOf(TseTarFixture.logMessage(0xAB, 11L, counter = 5L)))
        registerArchive(archive)
        val device = tarCovering(12L)

        val zip = export(deviceAnswering(device))

        val tars = zipEntries(zip).filter { it.first.endsWith(".tar") }
        assertEquals(listOf("tse/tse-export.tar", "tse/$ARCHIVE_NAME"), tars.map { it.first }, "TAR entries in ZIP order")
        assertTrue(device.contentEquals(tars[0].second), "the device TAR ships unchanged")
        assertTrue(archive.contentEquals(tars[1].second), "the archive ships unchanged")
        assertEquals(1, deviceCalls)
    }

    @Test
    fun `O6c a registered archive whose file is missing is named in the refusal`() {
        seedSignedClosing(tanr = 11L, extraSignedTanr = 12L)
        registerArchive(TseTarFixture.tar(listOf(TseTarFixture.logMessage(0xAB, 11L, counter = 5L)))).delete()

        val ex = assertFailsWith<PosException> { export(deviceAnswering(tarCovering(12L))) }

        assertEquals(PosErrorCode.TSE_EXPORT_INCOMPLETE to HttpStatusCode.Conflict, ex.code to ex.httpStatus)
        assertTrue(ex.message!!.contains(ARCHIVE_NAME), ex.message)
        assertTrue(ex.message!!.contains("is missing at"), ex.message)
        assertEquals(1, deviceCalls)
    }

    @Test
    fun `O7 the device's temp TAR file is deleted after the export`() {
        seedSignedClosing(tanr = 11L)

        val zip = export(deviceAnswering(tarCovering(11L)))

        val file = assertNotNull(lastDeviceFile)
        assertFalse(file.exists(), "the device's temp TAR is still at ${file.path}")
        assertTrue(zipNames(zip).contains("tse/tse-export.tar"), zipNames(zip).toString())
        assertEquals(1, deviceCalls)
    }

    // ── a cancelled request (O8/O8b, flipped by Decision 7: the cancellation propagates) ──────────

    @Test
    fun `O8 a request cancelled during the device export ends with the cancellation and builds no ZIP`() {
        seedSignedClosing()

        val outcome = cancelledDuringDeviceExport(allowMissingTseTar = false)

        assertTrue(outcome.exceptionOrNull() is CancellationException, "outcome: $outcome")
        assertEquals(1, deviceCalls)
        assertFalse(logged("successfully generated DSFinV-K export"), "no package is built: ${messages()}")
        assertEquals(emptyList(), errorsLogged(), "a cancellation is no failure")
    }

    @Test
    fun `O8b a request cancelled during the device export with allowMissingTseTar ends with the cancellation too`() {
        seedSignedClosing()

        val outcome = cancelledDuringDeviceExport(allowMissingTseTar = true)

        assertTrue(outcome.exceptionOrNull() is CancellationException, "outcome: $outcome")
        assertEquals(1, deviceCalls)
        assertFalse(logged("continuing WITHOUT TSE data as explicitly allowed"), "the opt-out is not taken: ${messages()}")
        assertFalse(logged("successfully generated DSFinV-K export"), "no package is built for a cancelled caller: ${messages()}")
        assertEquals(emptyList(), errorsLogged(), "a cancellation is no failure")
    }

    // ── /validate and /statistics ────────────────────────────────────────────────────────────────

    @Test
    fun `O9 validate and statistics over a range with an unclosed closing (endTime == startTime) report it`() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val now = currentTimeStamp()
        zBon(shop, admin, start = now, end = now)
        val service = service(null)

        val validation = runBlocking { service.validateExportData(START, END) }
        val statistics = runBlocking { service.getExportStatistics(START, END) }

        assertEquals(1, validation.unclosedZBonCount, validation.toString())
        assertTrue(validation.isValid && validation.canExport, validation.toString())
        assertEquals(1, statistics.totalZBons, statistics.toString())
        assertEquals(0, statistics.totalTransactions, statistics.toString())
    }

    @Test
    fun `O10 validate counts unsigned Vorgaenge per kind`() {
        seedUnsignedOfEveryKind()

        val validation = runBlocking { service(null).validateExportData(START, END) }

        assertEquals(5, validation.missingTseCount, validation.toString())
        assertEquals(
            listOf("5 transactions are missing TSE signatures (2 bills, 1 orders, 1 cash book entries, 1 cancellations)"),
            validation.warnings.filter { it.contains("missing TSE signatures") },
            validation.toString(),
        )
        assertTrue(validation.isValid, "an unsigned Vorgang is a warning, not an error: $validation")
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────────────────────

    private fun service(provider: TseAdminProvider?) = db.seed.dsfinvkExportService(tseAdminProvider = provider)

    private fun export(
        provider: TseAdminProvider,
        allowMissingTseTar: Boolean = false,
    ): ByteArray = runBlocking { service(provider).generateExport(request(allowMissingTseTar)) }

    private fun request(allowMissingTseTar: Boolean) =
        DsfinvkExportDto.ExportRequestDto(startDate = START, endDate = END, includeTseTar = true, allowMissingTseTar = allowMissingTseTar)

    /**
     * Runs the export in its own scope, cancels it once the device export has started, and answers
     * how it ended. The scope is a supervisor, so the export's own failure stays in the outcome.
     */
    private fun cancelledDuringDeviceExport(allowMissingTseTar: Boolean): Result<ByteArray> {
        val entered = CompletableDeferred<Unit>()
        val provider =
            recording {
                entered.complete(Unit)
                awaitCancellation()
            }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val export = scope.async { service(provider).generateExport(request(allowMissingTseTar)) }
            return runBlocking {
                withTimeout(30_000) { entered.await() }
                export.cancel()
                withTimeout(30_000) { runCatching { export.await() } }
            }
        } finally {
            scope.cancel()
        }
    }

    private fun deviceAnswering(tar: ByteArray): TseAdminProvider =
        recording {
            val file = File.createTempFile("tse", ".tar", deviceDir).apply { writeBytes(tar) }
            lastDeviceFile = file
            TseDto.ExportResultDto(success = true, exportType = "FULL", filePath = file.absolutePath, fileName = "tse-export.tar")
        }

    private fun deviceFailing(): TseAdminProvider = recording { throw IllegalStateException("device gone") }

    /** A provider whose only live method is exportFull, counted in [deviceCalls]; every other call fails. */
    private fun recording(exportFull: suspend () -> TseDto.ExportResultDto): TseAdminProvider {
        val unused =
            Proxy.newProxyInstance(
                TseAdminProvider::class.java.classLoader,
                arrayOf(TseAdminProvider::class.java),
            ) { _, method, _ -> throw NotImplementedError("TseAdminProvider.${method.name} is unused here") } as TseAdminProvider
        return object : TseAdminProvider by unused {
            override suspend fun exportFull(outputPath: String): TseDto.ExportResultDto {
                deviceCalls++
                return exportFull()
            }
        }
    }

    private fun tarCovering(vararg tanrs: Long): ByteArray = TseTarFixture.tar(tanrs.map { TseTarFixture.logMessage(0xAB, it, counter = it) })

    /** Shop, admin, one full-day closing (Z_NR 1) and a bill signed by device A with [tanr] (and [extraSignedTanr]). */
    private fun seedSignedClosing(
        tanr: Long = 11L,
        extraSignedTanr: Long? = null,
        shopTaxNumber: String? = "12345/67890",
    ): ShopInfoRecord =
        run {
            val admin = db.seed.admin()
            val shop = db.seed.shop(shopTaxNumber = shopTaxNumber, ustIdNr = null)
            val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 1L)
            signedBill(admin, zBon, "OUT-$tanr", tanr)
            extraSignedTanr?.let { signedBill(admin, zBon, "OUT-$it", it) }
            shop
        }

    private fun signedBill(
        admin: EmployeeRecord,
        zBon: Long,
        number: String,
        tanr: Long,
    ) {
        val tse =
            db.fiscal.tseTransaction(
                transactionNumber = tanr,
                signatureCounter = tanr,
                signature = "sig-$number",
                signatureAlgorithm = "ecdsa-plain-SHA384",
                tseSerialNumber = serialA,
                tseSerialHex = serialA,
                clientId = "POS-1",
                processType = "Kassenbeleg-V1",
                startTime = currentTimeStamp(),
                endTime = currentTimeStamp(),
                tseMode = TseMode.NORMAL,
                state = TseTransactionState.FINISHED,
            )
        bill(admin, zBon, number, tse)
    }

    private fun bill(
        admin: EmployeeRecord,
        zBon: Long,
        number: String,
        tse: Long?,
    ): Long {
        val tws = db.seed.tableSession("OUT-$number")
        val now = currentTimeStamp()
        return db.fiscal.bill(
            employeeId = admin.id,
            tableSessionId = tws.sessionId,
            billNumber = number,
            billAmount = BigDecimal("10.00"),
            paidAmount = BigDecimal("10.00"),
            tips = BigDecimal.ZERO,
            startTime = now,
            endTime = now,
            zBonId = zBon,
            tseTransactionId = tse,
            tseSigningStatus = if (tse == null) TseSigningStatus.PENDING else TseSigningStatus.SIGNED,
        )
    }

    /** Two unsigned bills and one signed, one unsigned order, Kassenbuch entry and cancellation, all in Z_NR 1. */
    private fun seedUnsignedOfEveryKind() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 1L)
        bill(admin, zBon, "U-1", null)
        bill(admin, zBon, "U-2", null)
        signedBill(admin, zBon, "S-1", 11L)
        val tws = db.seed.tableSession("OUT-ORD")
        val session = tws.sessionId
        val now = currentTimeStamp()
        db.fiscal.order(
            orderNumber = "OUT-ORD-1",
            employeeId = admin.id,
            tableSessionId = session,
            orderStatus = OrderStatus.CONFIRMED,
            orderTime = now,
            orderTotal = BigDecimal("5.00"),
            tseSigningStatus = TseSigningStatus.PENDING,
            isTraining = false,
            zBonId = zBon,
        )
        val vat = db.seed.defaultVatRates()[0]
        val product = db.seed.createProduct(db.seed.category("OUT Cat").id, "Cola", "OUT_COLA")
        val cancelled =
            db.fiscal.orderItem(
                sessionId = session,
                productId = product.id,
                unitPrice = BigDecimal("3.00"),
                finalPrice = BigDecimal("3.00"),
                vatId = vat,
                itemStatus = ItemStatus.CANCELLED,
                takeAway = false,
            )
        db.fiscal.cancellation(
            orderItemId = cancelled,
            reason = "outcome test",
            employeeId = admin.id,
            createdAt = now,
            zBonId = zBon,
            tseSigningStatus = TseSigningStatus.PENDING,
            isTraining = false,
        )
        db.fiscal.kassenbuchHeader(
            shopId = shop.shopId,
            cashBookId = db.seed.fiscalBook(shop.shopId).id,
            employeeId = db.seed.employeeByUsername("admin").id,
            entryType = KassenbuchEntryType.CASH_DEPOSIT,
            belegNr = "OUT-0001",
            belegDatum = "01.01.2026",
            belegtext = "Einlage",
            waehrung = "EUR",
            totalAmount = BigDecimal("5.00"),
            currentBalance = BigDecimal("5.00"),
            createdAt = now,
            isLocked = true,
            zBonId = zBon,
            isZbonAggregate = false,
            tseSigningStatus = TseSigningStatus.PENDING,
        )
    }

    private fun zBon(
        shop: ShopInfoRecord,
        admin: EmployeeRecord,
        start: LocalDateTime,
        end: LocalDateTime,
    ): Long =
        db.fiscal.zBon(
            shopId = shop.shopId,
            employeeId = admin.id,
            startTime = start,
            endTime = end,
            cancelledAmount = BigDecimal.ZERO,
            totalDiscounts = BigDecimal.ZERO,
            totalPosRevenue = BigDecimal.ZERO,
            adminTip = BigDecimal.ZERO,
            openingBalance = BigDecimal.ZERO,
            expenses = BigDecimal.ZERO,
            cashRevenue = BigDecimal.ZERO,
            closingBalance = BigDecimal.ZERO,
            createdAt = end,
            trainingRevenue = BigDecimal.ZERO,
            trainingBillCount = 0,
            refundAmount = BigDecimal.ZERO,
            stornoBillCount = 0,
            zbonNummer = 1L,
        )

    private fun storeKassenMeldungConfig(
        shop: ShopInfoRecord,
        value: kotlinx.serialization.json.JsonElement,
    ) {
        db.seed.rawSetting(shop.shopId, ConfigKey.KASSEN_MELDUNG_CONFIG, value.toString())
    }

    /** Registers [bytes] as an export-and-delete archive of device A covering TANR 11. */
    private fun registerArchive(bytes: ByteArray): File {
        val file = File(archiveDir, ARCHIVE_NAME).apply { writeBytes(bytes) }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        db.seed.write {
            TseExportArchiveRepositoryImpl(db.engine).insert(
                TseExportArchiveRecord(
                    fileName = ARCHIVE_NAME,
                    filePath = file.path,
                    tseSerialHex = serialA,
                    tanrFrom = 11L,
                    tanrTo = 11L,
                    signatureCounterFrom = 5L,
                    signatureCounterTo = 5L,
                    logTimeFrom = 1_784_000_000L,
                    logTimeTo = 1_784_000_000L,
                    sizeBytes = bytes.size.toLong(),
                    sha256 = sha,
                    origin = TseExportArchiveOrigin.EXPORT_AND_DELETE,
                    createdAt = currentTimeStamp(),
                    createdByEmployeeId = null,
                ),
            )
        }
        return file
    }

    private fun zipEntries(zip: ByteArray): List<Pair<String, ByteArray>> =
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            generateSequence { zis.nextEntry }.filterNot { it.isDirectory }.map { it.name to zis.readBytes() }.toList()
        }

    private fun zipNames(zip: ByteArray): List<String> = zipEntries(zip).map { it.first }

    private fun messages(): List<String> = logs.list.map { it.formattedMessage }

    private fun logged(fragment: String): Boolean = messages().any { it.contains(fragment) }

    private fun errorsLogged(): List<String> = logs.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }

    private companion object {
        const val START = "2000-01-01"
        const val END = "2100-01-01"
        const val ARCHIVE_NAME = "tse_export_before_delete_20260506_172401_874.tar"
    }
}
