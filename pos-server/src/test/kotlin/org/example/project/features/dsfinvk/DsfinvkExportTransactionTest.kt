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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseExportArchiveOrigin
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.export.dsfinvk.model.TseTarFile
import org.example.project.features.dsfinvk.data.service.DsfinvkExportServiceImpl
import org.example.project.features.dsfinvk.data.service.DsfinvkPackageRows
import org.example.project.features.dsfinvk.data.service.TseTarAssembly
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.tse.data.repository.TseExportArchiveRepositoryImpl
import org.example.project.features.tse.domain.models.TseExportArchiveRecord
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.repository.TseExportArchiveRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.TseTarFixture
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.tableSession
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import java.io.File
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Where the DSFinV-K export's transaction ends (rulings R6-Q1 (A), R6-Q3 (b); overview Decision 7): one read-only
 * REPEATABLE READ transaction holds every read, the archive rows among them, and the device export, every archive file
 * read and the ZIP run after it has ended. A cancellation during the device export ends the request, also when the
 * provider returns normally or answers a `PosException` to the cancelled caller (as `LocalTseAdminProvider` does: its
 * `runOperation` wraps a cancellation, and the device export itself blocks).
 *
 * Every step notes itself in [events]: the [SpyTransactor] its block's begin and its commit (after the delegate's run
 * returned), the archive register each serial read, the device its export, the [TseTarAssembly] its file reads and the
 * packager (the ZIP build itself) the package. Each also notes in [violations] a step that found a transaction open
 * (or, for the archive rows, none) — the "no transaction open" check of `ClosingForecastRig`.
 */
@Tag("testdb")
@DisplayName("DSFinV-K export — the read transaction ends before the device, the archive files and the ZIP")
class DsfinvkExportTransactionTest {
    private lateinit var db: FiscalTestDb

    private val serialA = "AB".repeat(32)
    private val serialB = "CD".repeat(32)
    private val serialC = "EF".repeat(32)

    @TempDir
    lateinit var deviceDir: File

    @TempDir
    lateinit var archiveDir: File

    private val events: MutableList<String> = CopyOnWriteArrayList()
    private val violations: MutableList<String> = CopyOnWriteArrayList()
    private var deviceCalls = 0

    private val serviceLogger = LoggerFactory.getLogger(DsfinvkExportServiceImpl::class.java) as Logger
    private val logs = ListAppender<ILoggingEvent>()

    private val tx by lazy { SpyTransactor(db.seed.repository<org.example.project.db.Transactor>()) }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
        logs.start()
        serviceLogger.addAppender(logs)
    }

    @AfterEach
    fun teardown() {
        serviceLogger.detachAppender(logs)
        db.close()
    }

    @Test
    fun `no transaction is open during the device export, the archive file reads and the package build`() {
        seed(listOf(0xAB to 11L, 0xAB to 12L))
        registerArchive(serialA, 0xAB, 11L)

        val zip = export(deviceAnswering(tarOf(0xAB to 12L)))

        assertTrue(zip.isNotEmpty())
        assertEquals(emptyList(), violations)
        assertEquals(
            listOf("tx-begin", "archives $serialA", "tx-commit", "exportFull", "readFile $ARCHIVE_NAME", "zip"),
            events,
            "one read transaction, then the device, the archive file and the ZIP",
        )
        assertEquals(listOf(false to Isolation.REPEATABLE_READ), tx.runs)
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(ints = [404, 422])
    fun `a refusal before the device call runs exactly one read transaction and no device call`(status: Int) {
        val expected =
            if (status == 404) {
                db.seed.admin()
                db.seed.shop()
                PosErrorCode.RESOURCE_NOT_FOUND to HttpStatusCode.NotFound
            } else {
                seed(listOf(0xAB to 11L), shopTaxNumber = null)
                PosErrorCode.VALIDATION_FAILED to HttpStatusCode.UnprocessableEntity
            }

        val ex = assertFailsWith<PosException> { export(deviceAnswering(tarOf(0xAB to 11L))) }

        assertEquals(expected, ex.code to ex.httpStatus)
        assertEquals(0, deviceCalls)
        assertEquals(listOf(false to Isolation.REPEATABLE_READ), tx.runs)
        assertEquals(listOf("tx-begin"), events, "refused inside the read, before any archive row, device or file")
    }

    @ParameterizedTest(name = "allowMissingTseTar={0}")
    @ValueSource(booleans = [false, true])
    fun `a cancellation during the device export propagates and builds no ZIP`(allowMissingTseTar: Boolean) {
        seed(listOf(0xAB to 11L))

        val outcome = cancelledDuringDeviceExport(allowMissingTseTar) { awaitCancellation() }

        assertCancelledWithoutPackage(outcome)
    }

    @ParameterizedTest(name = "allowMissingTseTar={0}")
    @ValueSource(booleans = [false, true])
    fun `a device export that returns normally to a cancelled caller builds no ZIP`(allowMissingTseTar: Boolean) {
        seed(listOf(0xAB to 11L))

        val outcome = cancelledDuringDeviceExport(allowMissingTseTar) { tarFile(tarOf(0xAB to 11L)) }

        assertCancelledWithoutPackage(outcome)
    }

    /** The check right after the device call on its own: the TAR needs the archive, and a gone caller never reads it. */
    @Test
    fun `a device export that returns normally to a cancelled caller reads no archive file`() {
        seed(listOf(0xAB to 11L, 0xAB to 12L))
        registerArchive(serialA, 0xAB, 11L)

        val outcome = cancelledDuringDeviceExport(allowMissingTseTar = false) { tarFile(tarOf(0xAB to 12L)) }

        assertCancelledWithoutPackage(outcome)
    }

    @ParameterizedTest(name = "allowMissingTseTar={0}")
    @ValueSource(booleans = [false, true])
    fun `a device export that answers a PosException to a cancelled caller builds no ZIP`(allowMissingTseTar: Boolean) {
        seed(listOf(0xAB to 11L))

        val outcome =
            cancelledDuringDeviceExport(allowMissingTseTar) {
                throw PosException(PosErrorCode.TSE_OPERATION_FAILED, HttpStatusCode.InternalServerError, "TSE exportFull failed")
            }

        assertCancelledWithoutPackage(outcome)
    }

    @Test
    fun `the archive rows read in the transaction are exactly the required serials'`() {
        seed(listOf(0xAB to 11L, 0xCD to 21L))
        registerArchive(serialC, 0xEF, 31L)

        export(deviceAnswering(tarOf(0xAB to 11L, 0xCD to 21L)))

        assertEquals(listOf("archives $serialA", "archives $serialB"), events.filter { it.startsWith("archives") })
        assertEquals(emptyList(), violations)
    }

    @Test
    fun `an export without the TAR reads no archive row and calls no device`() {
        seed(listOf(0xAB to 11L))

        runBlocking { service(deviceAnswering(tarOf(0xAB to 11L))).generateExport(request(includeTseTar = false, allowMissingTseTar = false)) }

        assertEquals(listOf("tx-begin", "tx-commit", "zip"), events)
        assertEquals(0, deviceCalls)
        assertEquals(emptyList(), violations)
    }

    @Test
    fun `validate and statistics each read in one REPEATABLE READ transaction`() {
        seed(listOf(0xAB to 11L))
        val service = service(null)

        runBlocking { service.validateExportData(START, END) }
        runBlocking { service.getExportStatistics(START, END) }

        assertEquals(listOf(false to Isolation.REPEATABLE_READ, false to Isolation.REPEATABLE_READ), tx.runs)
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────────────────────

    private fun inTransaction(): Boolean = db.engine.transactor.isInTransaction()

    /** The engine's transactor, noting each run's flags, its block's begin and its commit in [events]. */
    private inner class SpyTransactor(
        private val delegate: Transactor,
    ) : Transactor {
        val runs: MutableList<Pair<Boolean, Isolation>> = CopyOnWriteArrayList()

        override suspend fun <T> run(
            write: Boolean,
            isolation: Isolation,
            block: () -> T,
        ): T {
            runs += write to isolation
            return delegate
                .run(write, isolation) {
                    events += "tx-begin"
                    block()
                }.also { events += "tx-commit" }
        }

        override suspend fun <T> runIndependent(block: () -> T): T = error("the export writes nothing")

        override fun isInTransaction(): Boolean = delegate.isInTransaction()
    }

    /** The engine's archive register, noting each serial read and whether a transaction was open. */
    private val archives by lazy {
        object : TseExportArchiveRepository {
            private val delegate = TseExportArchiveRepositoryImpl(db.engine)

            override fun findBySha256(sha256: String) = delegate.findBySha256(sha256)

            override fun findBySerial(serialHex: String): List<TseExportArchiveRecord> {
                events += "archives $serialHex"
                if (!inTransaction()) violations += "archive rows of $serialHex read outside the transaction"
                return delegate.findBySerial(serialHex)
            }

            override fun insert(record: TseExportArchiveRecord) = delegate.insert(record)
        }
    }

    private val tarAssembly =
        TseTarAssembly(readFile = { path ->
            val file = File(path)
            events += "readFile ${file.name}"
            if (inTransaction()) violations += "archive file ${file.name} read in a transaction"
            file.takeIf(File::isFile)?.readBytes()
        })

    /** The ZIP build itself, noted in [events] and checked for an open transaction. */
    private val packager = { rows: DsfinvkPackageRows, tars: List<TseTarFile> ->
        events += "zip"
        if (inTransaction()) violations += "package built in a transaction"
        rows.zip(tars)
    }

    private fun service(provider: TseAdminProvider?) =
        db.seed.dsfinvkExportService(tseAdminProvider = provider, tx = tx, archives = archives, tseTarAssembly = tarAssembly, packager = packager)

    private fun export(provider: TseAdminProvider): ByteArray =
        runBlocking { service(provider).generateExport(request(includeTseTar = true, allowMissingTseTar = false)) }

    private fun request(
        includeTseTar: Boolean,
        allowMissingTseTar: Boolean,
    ) = DsfinvkExportDto.ExportRequestDto(
        startDate = START,
        endDate = END,
        includeTseTar = includeTseTar,
        allowMissingTseTar = allowMissingTseTar,
    )

    /**
     * Runs the export in a supervisor scope and cancels it once the device export has started. The device then runs
     * [afterCancel] — `awaitCancellation()` sees the cancellation; anything else runs after it, as a blocking export
     * or a provider that wraps the cancellation does. Answers how the export ended.
     */
    private fun cancelledDuringDeviceExport(
        allowMissingTseTar: Boolean,
        afterCancel: suspend () -> TseDto.ExportResultDto,
    ): Result<ByteArray> {
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val provider =
            recording {
                entered.complete(Unit)
                // Like a device call that does not observe the caller: wait, uncancellably, until it is cancelled.
                withContext(NonCancellable) { cancelled.await() }
                afterCancel()
            }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val export = scope.async { service(provider).generateExport(request(includeTseTar = true, allowMissingTseTar = allowMissingTseTar)) }
            return runBlocking {
                withTimeout(30_000) { entered.await() }
                export.cancel()
                cancelled.complete(Unit)
                withTimeout(30_000) { runCatching { export.await() } }
            }
        } finally {
            scope.cancel()
        }
    }

    /** The request ended with its cancellation after one device call: no ZIP built, no opt-out taken, no ERROR logged. */
    private fun assertCancelledWithoutPackage(outcome: Result<ByteArray>) {
        assertTrue(outcome.exceptionOrNull() is CancellationException, "outcome: $outcome")
        assertEquals(1, deviceCalls)
        assertEquals(listOf("tx-begin", "archives $serialA", "tx-commit", "exportFull"), events)
        assertEquals(emptyList(), violations)
        val messages = logs.list.map { it.formattedMessage }
        assertTrue(messages.none { it.contains("continuing WITHOUT TSE data") }, "opt-out taken: $messages")
        assertEquals(emptyList(), logs.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }, "a cancellation is no failure")
    }

    private fun deviceAnswering(tar: ByteArray): TseAdminProvider = recording { tarFile(tar) }

    /** The device's answer: [tar] written to a temp file in [deviceDir]. */
    private fun tarFile(tar: ByteArray): TseDto.ExportResultDto {
        val file = File.createTempFile("tse", ".tar", deviceDir).apply { writeBytes(tar) }
        return TseDto.ExportResultDto(success = true, exportType = "FULL", filePath = file.absolutePath, fileName = "tse-export.tar")
    }

    /** A provider whose only live method is exportFull, noted in [events] and checked for an open transaction. */
    private fun recording(exportFull: suspend () -> TseDto.ExportResultDto): TseAdminProvider {
        val unused =
            Proxy.newProxyInstance(
                TseAdminProvider::class.java.classLoader,
                arrayOf(TseAdminProvider::class.java),
            ) { _, method, _ -> throw NotImplementedError("TseAdminProvider.${method.name} is unused here") } as TseAdminProvider
        return object : TseAdminProvider by unused {
            override suspend fun exportFull(outputPath: String): TseDto.ExportResultDto {
                deviceCalls++
                events += "exportFull"
                if (inTransaction()) violations += "device export in a transaction"
                return exportFull()
            }
        }
    }

    private fun tarOf(vararg signed: Pair<Int, Long>): ByteArray =
        TseTarFixture.tar(signed.map { (serial, tanr) -> TseTarFixture.logMessage(serial, tanr, counter = tanr) })

    /** Shop, admin, one full-day closing (Z_NR 1) and one bill per `(serial byte, TANR)` in [signed], each signed by it. */
    private fun seed(
        signed: List<Pair<Int, Long>>,
        shopTaxNumber: String? = "12345/67890",
    ) {
        val admin = db.seed.admin()
        val shop = db.seed.shop(shopTaxNumber = shopTaxNumber, ustIdNr = null)
        val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 1L)
        signed.forEach { (serialByte, tanr) -> signedBill(admin, zBon, serialByte, tanr) }
    }

    private fun signedBill(
        admin: EmployeeRecord,
        zBon: Long,
        serialByte: Int,
        tanr: Long,
    ) {
        val serial = "%02X".format(serialByte).repeat(32)
        val tse =
            db.fiscal.tseTransaction(
                transactionNumber = tanr,
                signatureCounter = tanr,
                signature = "sig-$tanr",
                signatureAlgorithm = "ecdsa-plain-SHA384",
                tseSerialNumber = serial,
                tseSerialHex = serial,
                clientId = "POS-1",
                processType = "Kassenbeleg-V1",
                startTime = currentTimeStamp(),
                endTime = currentTimeStamp(),
                tseMode = TseMode.NORMAL,
                state = TseTransactionState.FINISHED,
            )
        val tws = db.seed.tableSession("TX-$tanr")
        val now = currentTimeStamp()
        db.fiscal.bill(
            employeeId = admin.id,
            tableSessionId = tws.sessionId,
            billNumber = "TX-$tanr",
            billAmount = BigDecimal("10.00"),
            paidAmount = BigDecimal("10.00"),
            tips = BigDecimal.ZERO,
            startTime = now,
            endTime = now,
            zBonId = zBon,
            tseTransactionId = tse,
            tseSigningStatus = TseSigningStatus.SIGNED,
        )
    }

    /** Registers an export-and-delete archive of [serialHex] holding [tanr], with its file in [archiveDir]. */
    private fun registerArchive(
        serialHex: String,
        serialByte: Int,
        tanr: Long,
    ) {
        val bytes = TseTarFixture.tar(listOf(TseTarFixture.logMessage(serialByte, tanr, counter = tanr)))
        val name = if (serialHex == serialA) ARCHIVE_NAME else "other_$ARCHIVE_NAME"
        val file = File(archiveDir, name).apply { writeBytes(bytes) }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        db.seed.write {
            TseExportArchiveRepositoryImpl(db.engine).insert(
                TseExportArchiveRecord(
                    fileName = name,
                    filePath = file.path,
                    tseSerialHex = serialHex,
                    tanrFrom = tanr,
                    tanrTo = tanr,
                    signatureCounterFrom = tanr,
                    signatureCounterTo = tanr,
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
    }

    private companion object {
        const val START = "2000-01-01"
        const val END = "2100-01-01"
        const val ARCHIVE_NAME = "tse_export_before_delete_20260506_172401_874.tar"
    }
}
