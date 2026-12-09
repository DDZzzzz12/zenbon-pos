package org.example.project.features.fiscalgolden

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.features.dsfinvk.domain.service.DsfinvkExportService
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.testutils.SourceRoots
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestSql
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The fiscal reads beside the DSFinV-K package, taken over one run of [FiscalGoldenScenario] at
 * `2026-03-04T08:00` (the package itself is [FiscalExportGoldenTest]'s `dsfinvk/`):
 *
 * - `dsfinvk-reads/validate.json`, `statistics.json`: `/validate` and `/statistics` over March 2026;
 * - `dsfinvk-reads/validate-empty.json`: `/validate` over February 2026, which holds no closing;
 * - `dsfinvk-notar/_entries.txt`: the entry list of the package exported without the TSE TAR. Its
 *   entries are not written out again: each must equal the `dsfinvk/` golden of the same name, so the
 *   CSVs are pinned once (N3, as [FiscalExportGoldenTest]);
 * - `setup-reads/kassen-meldung.json`: the `GET /api/v1/config/1/kassen-meldung` body, verbatim, and
 *   `setup-reads/kassen-meldung-pdf.txt`: its PDF as name, page count and text SHA-256 (N4).
 *
 * The scenario's [RecordingTseAdmin] answers only `exportFull`; its `getInfo` throws an `Error` the
 * Kassenmeldung route does not catch. The Kassenmeldung reads therefore run with [INFO], a fixed
 * device answer loaded over the scenario's admin after the scenario ran (nothing in the scenario
 * calls `getInfo`).
 *
 * Clock reads besides the [GoldenClock]: none in `/validate`, `/statistics` or the Kassenmeldung
 * JSON. The Kassenmeldung PDF has one, its footer `Erstellt am <dd.MM.yyyy> — POS System`
 * (`GenerateKassenmeldung.kt`, `LocalDate.now()`, the wall clock): that one line is excluded by name
 * from the text hash, only when it carries the run date or the day after, and the golden says so in
 * its `excluded-line`. The PDF's "Zertifikat gültig bis" is [INFO]'s fixed epoch rendered in the
 * system zone; the epoch is noon UTC, so it is the same date in every zone within ±11 h.
 */
@Tag("testdb")
class FiscalExportReadsGoldenTest {
    @TempDir
    lateinit var docRoot: File

    /** The scenario's database, set by each case from its result. */
    private lateinit var sql: TestSql

    @Test
    fun `the export reads and the Kassenmeldung match the goldens`() =
        FiscalGoldenScenario(docRoot).app { client, result ->
            sql = result.sql
            val normalizer = GoldenNormalizer(docRoot.absolutePath, result.runDate, result.runStart)
            val service = GlobalContext.get().get<DsfinvkExportService>()
            val checks = mutableListOf<() -> Unit>()

            val validate = service.validateExportData(START, END)
            val statistics = service.getExportStatistics(START, END)
            val validateEmpty = service.validateExportData(EMPTY_START, EMPTY_END)
            checks += json("dsfinvk-reads/validate.json", DsfinvkExportDto.ValidationResultDto.serializer(), validate, normalizer)
            checks += json("dsfinvk-reads/statistics.json", DsfinvkExportDto.ExportStatisticsDto.serializer(), statistics, normalizer)
            checks += json("dsfinvk-reads/validate-empty.json", DsfinvkExportDto.ValidationResultDto.serializer(), validateEmpty, normalizer)

            val exportsBefore = result.admin.exports
            val noTar = zipEntries(service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = START, endDate = END, includeTseTar = false)))
            assertEquals(exportsBefore, result.admin.exports, "an export without the TAR must not call exportFull")
            checks += noTarChecks(noTar, normalizer)

            useFixedDeviceInfo(result.admin)
            checks += kassenMeldungChecks(client, result, normalizer)

            // Landmarks, asserted from the answers as base returns them.
            assertTrue(validate.isValid, "validate: $validate")
            assertEquals(unsignedVorgaengeInMarch(), validate.missingTseCount, "validate.missingTseCount: $validate")
            assertEquals(1, statistics.totalZBons, "statistics: $statistics")
            assertFalse(validateEmpty.isValid, "validate-empty: $validateEmpty")
            assertTrue(validateEmpty.errors.any { it.startsWith("No Z-reports found") }, "validate-empty: $validateEmpty")
            assertTrue(noTar.none { it.first.endsWith(".tar") }, "a package without the TAR carries a TAR: ${noTar.map { it.first }}")

            GoldenFiles.assertAll(checks)
        }

    /**
     * `_entries.txt` of the TAR-less package (name and compared size, ZIP order) and one check per
     * entry against the `dsfinvk/` golden of the same name, normalised in ZIP order as
     * [FiscalExportGoldenTest] does, so the UUID tokens are numbered the same way.
     */
    private fun noTarChecks(
        entries: List<Pair<String, ByteArray>>,
        normalizer: GoldenNormalizer,
    ): List<() -> Unit> {
        val index = StringBuilder()
        val checks = mutableListOf<() -> Unit>()
        entries.forEach { (name, bytes) ->
            val compared = normalizer.normalizeBytes(bytes)
            index.append("$name\t${compared.size}\n")
            checks += { assertEqualsExistingGolden("dsfinvk/${name.removePrefix("dsfinvk/")}", compared) }
        }
        val listing = index.toString()
        return listOf<() -> Unit>({ GoldenFiles.assertText("dsfinvk-notar/_entries.txt", listing) }) + checks
    }

    /**
     * [actual] equals the existing golden [name] (owned by [FiscalExportGoldenTest]), read only: unlike
     * [GoldenFiles.assertBytes] this never records, so a record run of this class cannot rewrite it.
     */
    private fun assertEqualsExistingGolden(
        name: String,
        actual: ByteArray,
    ) {
        val file = File(SourceRoots.repoRoot, "pos-server/src/test/resources/fiscal-golden/$name")
        if (!file.isFile) throw AssertionError("golden $name of the TAR package is missing (${file.absolutePath})")
        if (!file.readBytes().contentEquals(actual)) throw AssertionError("golden $name differs in the package without the TAR")
    }

    private suspend fun kassenMeldungChecks(
        client: HttpClient,
        result: FiscalGoldenScenario.Result,
        normalizer: GoldenNormalizer,
    ): List<() -> Unit> {
        val token = TestAuthHelper.loginAs(client, "admin", deviceId = FiscalGoldenScenario.T1_DEVICE)
        val data = client.get("/api/v1/config/1/kassen-meldung") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, data.status, data.bodyAsText())
        val body = normalizer.normalize(data.bodyAsText())

        val pdf = client.get("/api/v1/config/1/kassen-meldung/pdf") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, pdf.status, pdf.bodyAsText())
        val disposition = pdf.headers[HttpHeaders.ContentDisposition].orEmpty()
        val name = Regex("filename=\"([^\"]+)\"").find(disposition)?.groupValues?.get(1) ?: "<no filename: $disposition>"
        val summary = pdfSummary(name, pdf.bodyAsBytes(), result.runDate)
        return listOf(
            { GoldenFiles.assertText("setup-reads/kassen-meldung.json", body) },
            { GoldenFiles.assertText("setup-reads/kassen-meldung-pdf.txt", summary) },
        )
    }

    /** Replaces the scenario's admin by one that answers `getInfo` with [INFO] and delegates the rest to it. */
    private fun useFixedDeviceInfo(admin: RecordingTseAdmin) {
        loadKoinModules(
            module {
                single<TseAdminProvider> {
                    object : TseAdminProvider by admin {
                        override suspend fun getInfo(): TseDto.TseInfoDto = INFO
                    }
                }
            },
        )
    }

    /**
     * N4: name, page count and the SHA-256 of the `PDFTextStripper` text, with the wall-clock footer
     * line excluded by name (see the class KDoc). Exactly one such line must be there.
     */
    private fun pdfSummary(
        name: String,
        bytes: ByteArray,
        runDate: LocalDate,
    ): String =
        Loader.loadPDF(bytes).use { pdf ->
            val text = PDFTextStripper().getText(pdf)
            val footers = listOf(runDate, runDate.plusDays(1)).map { "Erstellt am ${it.format(PDF_DATE)} — POS System" }
            val lines = text.split("\n")
            val excluded = lines.filter { it.trimEnd('\r') in footers }
            assertEquals(1, excluded.size, "the Kassenmeldung PDF's wall-clock footer, expected once:\n$text")
            val hashed = lines.filterNot { it.trimEnd('\r') in footers }.joinToString("\n")
            "name=$name\npages=${pdf.numberOfPages}\ntext-sha256=${sha256Hex(hashed.toByteArray(Charsets.UTF_8))}\n" +
                "excluded-line=Erstellt am <rundate> — POS System\n"
        }

    /**
     * The Vorgänge of March's closings without a TSE transaction, counted in SQL by the recorded
     * closing (the selector `/validate` documents): bills, orders and cancellations, and the
     * Kassenbuch entries of a fiscal book that are not the Z-Bon aggregate.
     */
    private fun unsignedVorgaengeInMarch(): Int {
        val march = "(SELECT zbon_id FROM zbon WHERE created_at >= '2026-03-01 00:00:00' AND created_at < '2026-04-01 00:00:00')"
        val counts =
            listOf("bill", "t_order", "cancellation").map { table ->
                sql.long("SELECT count(*) FROM $table WHERE zbon_id IN $march AND tse_transaction_id IS NULL")
            } +
                sql.long(
                    "SELECT count(*) FROM kassenbuch_header h JOIN cash_book b ON b.id = h.cash_book_id " +
                        "WHERE h.zbon_id IN $march AND h.tse_transaction_id IS NULL AND NOT h.is_zbon_aggregate AND b.is_fiscal",
                )
        return counts.sum().toInt()
    }

    private fun <T> json(
        name: String,
        serializer: KSerializer<T>,
        value: T,
        normalizer: GoldenNormalizer,
    ): () -> Unit {
        val text = normalizer.normalize(goldenJson.encodeToString(serializer, value) + "\n")
        return { GoldenFiles.assertText(name, text) }
    }

    private fun zipEntries(bytes: ByteArray): List<Pair<String, ByteArray>> =
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            generateSequence { zip.nextEntry }
                .filterNot { it.isDirectory }
                .map { it.name to zip.readBytes() }
                .toList()
        }

    private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val START = "2026-03-01"
        const val END = "2026-03-31"
        const val EMPTY_START = "2026-02-01"
        const val EMPTY_END = "2026-02-28"
        val PDF_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy")
        val goldenJson =
            Json {
                prettyPrint = true
                encodeDefaults = true
            }

        /** A fixed device answer: the scenario device's serial (32 × `0xAA`), a Swissbit description, noon UTC 2030-06-15. */
        val INFO =
            TseDto.TseInfoDto(
                initializationState = "INITIALIZED",
                hasValidTime = true,
                hasPassedSelfTest = true,
                isDevelopmentFirmware = false,
                capacity = 8_000_000_000L,
                size = 1_000_000L,
                hasChangedPuk = true,
                hasChangedAdminPin = true,
                hasChangedTimeAdminPin = true,
                timeUntilNextSelfTest = 3600,
                startedTransactions = 0,
                maxStartedTransactions = 512,
                createdSignatures = 42,
                maxSignatures = 20_000_000,
                remainingSignatures = 19_999_958,
                maxTimeSynchronizationDelay = 7200,
                maxUpdateDelay = 45,
                tsePublicKey = "04" + "AB".repeat(48),
                timeUntilNextTimeSynchronization = 7000,
                tseSerialNumberBytes = "AA".repeat(32),
                tseSerialNumberHex = "AA".repeat(32),
                tseDescription = "BSI-K-TR-0563",
                registeredClients = 2,
                maxRegisteredClients = 100,
                certificateExpirationDate = 1_907_755_200L,
                tarExportSizeInSectors = 68,
                tarExportSize = 34_816,
                hardwareVersion = 1,
                softwareVersion = 1,
                formFactor = "USB",
            )
    }
}
