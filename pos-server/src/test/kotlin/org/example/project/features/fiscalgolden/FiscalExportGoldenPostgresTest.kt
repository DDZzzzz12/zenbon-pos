package org.example.project.features.fiscalgolden

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.features.dsfinvk.domain.service.DsfinvkExportService
import org.example.project.testutils.SourceRoots
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.TestSql
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The DSFinV-K package, `/validate`, `/statistics` and the month close of March 2026 on a real
 * PostgreSQL, against the goldens the golden suite pins ([FiscalExportGoldenTest], [FiscalExportReadsGoldenTest],
 * [FiscalRowsGoldenTest]). The same [FiscalGoldenScenario] day runs on its fresh `TestDb` database; every
 * output goes through the golden normalisation rules (N1, N2, N3 and the TAR listing by SHA-256), in the order of those tests:
 * the package in ZIP order first, so the UUID tokens are numbered the same way when the rows come in
 * the same order.
 *
 * The goldens are only read here, never recorded: a record run of this class cannot rewrite a
 * golden with Postgres output. Every Postgres output is also written to
 * `pos-server/build/fiscal-golden-postgres/` so a difference can be read whole.
 *
 * Every read of the export is ordered by id (R6-Q2 (b)), so no output depends on the engine's scan order
 * (index-entry order for indexed reads, heap order for a seq scan): every file must equal its golden byte for byte.
 * A difference is a defect, and the case fails naming every differing file and its first differing line. (On the
 * start code six DSFinV-K files came back row-reordered here, slice-6 Task 2 report.)
 */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 600, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@DisplayName("The DSFinV-K export, its reads and the month close on Postgres against the H2 goldens")
class FiscalExportGoldenPostgresTest {
    @TempDir
    lateinit var docRoot: File

    /** The scenario's database, set by each case from its result. */
    private lateinit var sql: TestSql

    @Test
    fun `the export, its reads and the month close equal the H2 goldens`() =
        FiscalGoldenScenario(docRoot).app { client, result ->
            sql = result.sql
            val normalizer = GoldenNormalizer(docRoot.absolutePath, result.runDate, result.runStart)
            val service = GlobalContext.get().get<DsfinvkExportService>()
            val actual = linkedMapOf<String, ByteArray>()

            val dsfinvk = zipEntries(service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = START, endDate = END, includeTseTar = true)))
            val tarName = assertNotNull(result.admin.lastFileName, "the export did not call exportFull")
            val tarEntries = dsfinvk.filter { it.first.endsWith(".tar") }
            assertEquals(listOf("tse/$tarName"), tarEntries.map { it.first }, "TAR entries of the DSFinV-K package")
            assertContentEquals(assertNotNull(result.admin.lastTar), tarEntries.single().second, "the shipped TAR is not the device's export")
            actual += packageFiles(dsfinvk, normalizer, tarEntries.single().first)

            actual["dsfinvk-reads/validate.json"] =
                json(DsfinvkExportDto.ValidationResultDto.serializer(), service.validateExportData(START, END), normalizer)
            actual["dsfinvk-reads/statistics.json"] =
                json(DsfinvkExportDto.ExportStatisticsDto.serializer(), service.getExportStatistics(START, END), normalizer)
            actual["monthlyclose/2026-03.json"] =
                GoldenNormalizer(docRoot.absolutePath, result.runDate).normalize(monthlyClose(client, result.seed)).toByteArray(Charsets.UTF_8)

            actual.forEach { (name, bytes) -> File(OUTPUT_DIR, name).apply { parentFile.mkdirs() }.writeBytes(bytes) }
            val differences = actual.mapNotNull { (name, bytes) -> differenceFromGolden(name, bytes) }
            if (differences.isNotEmpty()) {
                throw AssertionError(
                    "${differences.size} of ${actual.size} file(s) differ from the H2 golden on Postgres " +
                        "(output in ${OUTPUT_DIR.absolutePath}):\n" + differences.joinToString("\n"),
                )
            }
        }

    /** `dsfinvk/_entries.txt` and every package entry as [FiscalExportGoldenTest] compares it (the package holds no PDF). */
    private fun packageFiles(
        entries: List<Pair<String, ByteArray>>,
        normalizer: GoldenNormalizer,
        tarEntry: String,
    ): Map<String, ByteArray> {
        val index = StringBuilder()
        val files = linkedMapOf<String, ByteArray>()
        entries.forEach { (name, bytes) ->
            if (name == tarEntry) {
                index.append("$name\t${bytes.size}\tsha256=${sha256Hex(bytes)}\n")
            } else {
                val compared = normalizer.normalizeBytes(bytes)
                index.append("$name\t${compared.size}\n")
                files["dsfinvk/${name.removePrefix("dsfinvk/")}"] = compared
            }
        }
        return linkedMapOf("dsfinvk/_entries.txt" to index.toString().toByteArray(Charsets.UTF_8)) + files
    }

    private suspend fun monthlyClose(
        client: HttpClient,
        seed: TestSeed,
    ): String {
        seed.manager(employeeNumber = "GOLD_MGR", username = "manager")
        val token = TestAuthHelper.loginAs(client, "manager")
        val response =
            client.get(
                "/api/v1/monthly-close?periodStart=2026-03-01T00:00:00&periodEnd=2026-04-01T00:00:00" +
                    "&comparePreviousPeriod=false&cadence=MANUAL",
            ) { bearerAuth(token) }
        val text = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, text)
        return prettyJson.encodeToString(JsonElement.serializer(), Json.parseToJsonElement(text))
    }

    private fun <T> json(
        serializer: KSerializer<T>,
        value: T,
        normalizer: GoldenNormalizer,
    ): ByteArray = normalizer.normalize(goldenJson.encodeToString(serializer, value) + "\n").toByteArray(Charsets.UTF_8)

    /** Null when [actual] equals the golden [name]; otherwise the file and its first differing line. Never records. */
    private fun differenceFromGolden(
        name: String,
        actual: ByteArray,
    ): String? {
        val file = File(GOLDEN_ROOT, name)
        if (!file.isFile) return "golden $name is missing (${file.absolutePath})"
        val expected = file.readBytes()
        if (expected.contentEquals(actual)) return null
        val want = linesOf(expected)
        val got = linesOf(actual)
        val index = (0 until maxOf(want.size, got.size)).first { want.getOrNull(it) != got.getOrNull(it) }
        val permutation = if (want.sorted() == got.sorted()) " (same lines, different order)" else ""
        return "golden $name differs$permutation: first difference on line ${index + 1}:\n" +
            "  expected: ${want.getOrNull(index) ?: "<end of file>"}\n" +
            "  actual:   ${got.getOrNull(index) ?: "<end of file>"}"
    }

    /** Lines split on LF only, so a CR stays inside its line and is shown as `\r` (as [GoldenFiles]). */
    private fun linesOf(bytes: ByteArray): List<String> =
        String(bytes, Charsets.ISO_8859_1)
            .split("\n")
            .map { String(it.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).replace("\r", "\\r") }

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
        val GOLDEN_ROOT = File(SourceRoots.repoRoot, "pos-server/src/test/resources/fiscal-golden")
        val OUTPUT_DIR = File(SourceRoots.repoRoot, "pos-server/build/fiscal-golden-postgres")
        val prettyJson = Json { prettyPrint = true }
        val goldenJson =
            Json {
                prettyPrint = true
                encodeDefaults = true
            }
    }
}
