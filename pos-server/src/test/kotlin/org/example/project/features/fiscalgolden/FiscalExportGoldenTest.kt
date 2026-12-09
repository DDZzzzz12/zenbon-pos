package org.example.project.features.fiscalgolden

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.datev.Kontenrahmen
import org.example.project.core.utils.datev.DatevAccountMappingDefaults
import org.example.project.features.dsfinvk.domain.service.DsfinvkExportService
import org.example.project.features.kassenbuch.domain.service.DatevBuchungsstapelBelegeExportService
import org.example.project.features.kassenbuch.domain.service.DatevBuchungsstapelExportService
import org.example.project.features.kassenbuch.domain.service.DatevXmlExportService
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.seed.asDbBoolean
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Goldens (a) and (b) of the fiscal characterisation, taken over one run of [FiscalGoldenScenario]
 * (NORMAL device) at `2026-03-04T08:00`:
 *
 * - (a) the DSFinV-K package of March 2026 with the TSE TAR (`dsfinvk/`);
 * - (b) the three DATEV Kassenbuch exports of March 2026: the DATEV XML ZIP (`datev/xml/`), the
 *   `EXTF_Buchungsstapel.csv` (`datev/buchungsstapel.csv`) and the Buchungsstapel-mit-Belegen ZIP
 *   (`datev/belege/`).
 *
 * A ZIP is never compared as bytes (N3): its entry list goes into `_entries.txt` (name and size of the
 * compared bytes, in ZIP order) and each entry into its own golden. A PDF entry is recorded as its
 * name, page count and the SHA-256 of its `PDFTextStripper` text (N4) in `<name>.txt`. The TSE TAR is
 * the [RecordingTseAdmin]'s own output, so it is checked equal to it and listed by SHA-256 only.
 * Every other entry, and the plain CSV, goes through the run's one [GoldenNormalizer] (N1, N2) as
 * ISO-8859-1 text, a byte-for-byte bijection, so CRLF and every non-ASCII byte are kept whatever the
 * file's own encoding. A generated PDF's name carries the wall-clock date and its content hash (N6,
 * as in the `documents` dump); it is masked in the entry name and, as that exact name, where another
 * entry of the same ZIP refers to it. The DATEV files' own creation stamps (EXTF header field 6,
 * `document.xml`'s `archive/header/date`) are written with the wall clock and get N7.
 *
 * The DATEV exports need their configuration (Berater/Mandant, the account mapping), which the
 * scenario does not book; it is written just before they run and removed again afterwards.
 */
@Tag("testdb")
class FiscalExportGoldenTest {
    @TempDir
    lateinit var docRoot: File

    /** The scenario's database, set by each case from its result. */
    private lateinit var sql: TestSql

    @Test
    fun `exports match the goldens`() =
        FiscalGoldenScenario(docRoot).app { _, result ->
            sql = result.sql
            val normalizer = GoldenNormalizer(docRoot.absolutePath, result.runDate, result.runStart)
            val checks = mutableListOf<() -> Unit>()
            val koin = GlobalContext.get()

            val dsfinvk = zipEntries(koin.get<DsfinvkExportService>().generateExport(dsfinvkRequest()))
            val tarName = assertNotNull(result.admin.lastFileName, "the export did not call exportFull")
            val tar = assertNotNull(result.admin.lastTar)
            val tarEntries = dsfinvk.filter { it.first.endsWith(".tar") }
            assertEquals(listOf("tse/$tarName"), tarEntries.map { it.first }, "TAR entries of the DSFinV-K package")
            assertContentEquals(tar, tarEntries.single().second, "the shipped TAR is not the device's export")
            checks += zipChecks("dsfinvk", dsfinvk, normalizer, tarEntry = tarEntries.single().first)

            withDatevConfig(result.seed) {
                val admin = UUID.fromString(result.adminEmployeeId)
                val xml = koin.get<DatevXmlExportService>().exportTransient(START, END, admin)
                checks += zipChecks("datev/xml", zipEntries(xml.bytes), normalizer)
                val csv = koin.get<DatevBuchungsstapelExportService>().exportTransient(START, END, admin)
                val csvBytes = normalizer.normalizeBytes(normalizer.maskExtfCreated(csv.bytes))
                checks += { GoldenFiles.assertBytes("datev/buchungsstapel.csv", csvBytes) }
                val belege = koin.get<DatevBuchungsstapelBelegeExportService>().exportTransient(START, END, admin)
                checks += zipChecks("datev/belege", zipEntries(belege.bytes), normalizer)
            }
            GoldenFiles.assertAll(checks)
        }

    @Test
    fun `the export covers the scenario`() =
        FiscalGoldenScenario(docRoot).app { _, result ->
            sql = result.sql
            val koin = GlobalContext.get()
            val dsfinvk = zipEntries(koin.get<DsfinvkExportService>().generateExport(dsfinvkRequest())).toMap()
            val transactions = csvRows(dsfinvk.getValue("dsfinvk/transactions.csv"))
            val header = transactions.first()
            val column = header.withIndex().associate { (i, name) -> name to i }
            val rows = transactions.drop(1)

            fun bons(
                type: String,
                name: String? = null,
            ) = rows.filter { it[column.getValue("BON_TYP")] == type && (name == null || it[column.getValue("BON_NAME")] == name) }
            assertTrue(bons("Beleg", "Storno").any { it[column.getValue("BON_STORNO")] == "1" }, "no Storno Bon: $rows")
            assertTrue(bons("AVTraining").isNotEmpty(), "no training Bon: $rows")
            // Step 3b: the table-service order and its cancelled line.
            assertEquals(1, bons("AVBestellung", "Bestellung").size, "order Bons: $rows")
            assertEquals(1, bons("AVBestellung", "Storno").size, "cancellation Bons: $rows")
            // Z_KASSE_ID is the register (one for both tills); the till is TERMINAL_ID.
            assertEquals(setOf("SN-1"), rows.map { it[column.getValue("Z_KASSE_ID")] }.toSet(), "Z_KASSE_ID")
            val terminals = rows.map { it[column.getValue("TERMINAL_ID")] }.toSet()
            assertTrue(terminals.containsAll(listOf(FiscalGoldenScenario.T1_CLIENT, FiscalGoldenScenario.T2_CLIENT)), "terminals: $terminals")

            val cases = String(dsfinvk.getValue("dsfinvk/businesscases.csv"), Charsets.UTF_8)
            // Step 3 sells a Mehrzweckgutschein at the counter of T2 and redeems an external one.
            listOf("\"Pfand\"", "\"MehrzweckgutscheinKauf\"", "\"MehrzweckgutscheinEinloesung\"").forEach { type ->
                assertTrue(cases.contains(type), "no $type business case:\n$cases")
            }

            withDatevConfig(result.seed) {
                val admin = UUID.fromString(result.adminEmployeeId)
                val xml = koin.get<DatevXmlExportService>().exportTransient(START, END, admin)
                val ledgers = zipEntries(xml.bytes).filter { it.first.endsWith(".xml") && it.first != "document.xml" }
                val bookings = ledgers.sumOf { Regex("<cashLedger[ >]").findAll(String(it.second, Charsets.UTF_8)).count() }
                assertTrue(bookings >= 12, "DATEV XML Kassenbuch bookings: $bookings")
                // The counter voucher sale (step 3, 30.00 cash) is the day's only 0 % takings: the Z-Bon entry's TE0% line.
                val voucherTakings =
                    Regex("<amount>30\\.00</amount>\\s*<accountNo>[0-9]+</accountNo>\\s*<currencyCode>EUR</currencyCode>\\s*<bookingText>TE0%</bookingText>")
                assertTrue(ledgers.any { voucherTakings.containsMatchIn(String(it.second, Charsets.UTF_8)) }, "no TE0% 30.00 booking in the DATEV XML")

                val csv = String(koin.get<DatevBuchungsstapelExportService>().exportTransient(START, END, admin).bytes, Charsets.ISO_8859_1).lines()
                assertTrue(csv.size > 20, "Buchungsstapel lines: ${csv.size}")
                assertTrue(csv.any { it.startsWith("30,00;\"S\";") && it.contains(";\"TE0%\";") }, "no TE0% 30,00 row in the Buchungsstapel")
                val belege = zipEntries(koin.get<DatevBuchungsstapelBelegeExportService>().exportTransient(START, END, admin).bytes)
                assertTrue(belege.any { it.first.endsWith(".pdf") }, "no PDF in the Buchungsstapel mit Belegen: ${belege.map { it.first }}")
            }
        }

    /**
     * The checks of one ZIP: `<dir>/_entries.txt` and one golden per entry. [tarEntry], if given, is
     * listed by SHA-256 and not written out (the caller has compared it with the device's export).
     */
    private fun zipChecks(
        dir: String,
        entries: List<Pair<String, ByteArray>>,
        normalizer: GoldenNormalizer,
        tarEntry: String? = null,
    ): List<() -> Unit> {
        // Only a PDF PDFBox wrote gets N4; the scenario's own uploads (`beleg-N.pdf`, a fixed
        // `%PDF-1.4 <name>` stub PDFBox cannot open) are fixed bytes and are compared as such.
        val pdfNames =
            entries
                .filter { (name, bytes) -> name.endsWith(".pdf") && isPdf(bytes) && opensAsPdf(bytes) }
                .associate { (name, bytes) -> name to normalizer.normalizeDocumentName(name, bytes) }
        val index = StringBuilder()
        val checks = mutableListOf<() -> Unit>()
        entries.forEach { (name, bytes) ->
            val shownName = pdfNames[name] ?: name
            when {
                name == tarEntry -> index.append("$name\t${bytes.size}\tsha256=${sha256Hex(bytes)}\n")
                name in pdfNames -> {
                    val text = pdfSummary(shownName, bytes)
                    index.append("$shownName\tpdf\n")
                    checks += { GoldenFiles.assertText("$dir/${fileNameOf(shownName)}.txt", text) }
                }
                else -> {
                    val stamped = creationStampMasked(name, bytes, normalizer)
                    val renamed = pdfNames.entries.fold(String(stamped, Charsets.ISO_8859_1)) { text, (raw, masked) -> text.replace(raw, masked) }
                    val compared = normalizer.normalizeBytes(renamed.toByteArray(Charsets.ISO_8859_1))
                    val golden = "$dir/${name.removePrefix("$dir/")}"
                    index.append("$name\t${compared.size}\n")
                    checks += { GoldenFiles.assertBytes(golden, compared) }
                }
            }
        }
        val listing = index.toString()
        return listOf<() -> Unit>({ GoldenFiles.assertText("$dir/_entries.txt", listing) }) + checks
    }

    /** N7 on the two DATEV files that stamp their own creation: the EXTF CSV's header and `document.xml`. */
    private fun creationStampMasked(
        name: String,
        bytes: ByteArray,
        normalizer: GoldenNormalizer,
    ): ByteArray =
        when (name) {
            "EXTF_Buchungsstapel.csv" -> normalizer.maskExtfCreated(bytes)
            "document.xml" -> normalizer.maskDocumentXmlCreated(bytes)
            else -> bytes
        }

    /** N4: a PDF as its name, page count and the SHA-256 of its text. */
    private fun pdfSummary(
        name: String,
        bytes: ByteArray,
    ): String =
        Loader.loadPDF(bytes).use { pdf ->
            val text = PDFTextStripper().getText(pdf)
            "name=$name\npages=${pdf.numberOfPages}\ntext-sha256=${sha256Hex(text.toByteArray(Charsets.UTF_8))}\n"
        }

    /** A golden file name for [name]: the N6 tokens' angle brackets are not kept in a path. */
    private fun fileNameOf(name: String): String = name.replace("<", "").replace(">", "")

    private fun zipEntries(bytes: ByteArray): List<Pair<String, ByteArray>> =
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            generateSequence { zip.nextEntry }
                .filterNot { it.isDirectory }
                .map { it.name to zip.readBytes() }
                .toList()
        }

    private fun csvRows(bytes: ByteArray): List<List<String>> =
        String(bytes, Charsets.UTF_8)
            .split("\r\n", "\n")
            .filter { it.isNotEmpty() }
            .map { line -> line.split(";").map { it.trim('"') } }

    private fun opensAsPdf(bytes: ByteArray): Boolean =
        try {
            Loader.loadPDF(bytes).close()
            true
        } catch (_: IOException) {
            false
        }

    private fun isPdf(bytes: ByteArray): Boolean = bytes.size >= 5 && String(bytes, 0, 5, Charsets.US_ASCII) == "%PDF-"

    private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun dsfinvkRequest() = DsfinvkExportDto.ExportRequestDto(startDate = START, endDate = END, includeTseTar = true)

    /** Runs [block] with the DATEV configuration of shop 1 in place, then removes it and refreshes the cache. */
    private suspend fun withDatevConfig(
        seed: TestSeed,
        block: suspend () -> Unit,
    ) {
        seedDatevConfig(seed)
        try {
            block()
        } finally {
            DATEV_KEYS.forEach { seed.deleteSetting(1L, it) }
            ShopConfigurationManager.refreshConfiguration()
        }
    }

    private fun seedDatevConfig(seed: TestSeed) {
        run {
            val config =
                buildJsonObject {
                    put("enabled", true)
                    put("kassenName", "Kasse")
                    put("exportPath", "")
                    put("consultantNumber", "12345")
                    put("clientNumber", "67890")
                    put("datevExportCadence", "MONTHLY")
                }
            // Every non-cash tender gets the default account (ordered by id, so the mapping is the same each run).
            val nonCash =
                sql.rows("SELECT id, is_voucher FROM payment_type WHERE NOT is_cash ORDER BY id").map {
                    DatevAccountMappingDefaults.PaymentTypeSeed(
                        id = (it.getValue("id") as Number).toLong(),
                        isVoucher = it.getValue("is_voucher").asDbBoolean(),
                    )
                }
            val mapping = DatevAccountMappingDefaults.seed(Kontenrahmen.SKR03, nonCashPaymentTypes = nonCash)
            listOf(
                ConfigKey.DATEV_XML_CONFIG to config,
                ConfigKey.DATEV_ACCOUNT_MAPPING to Json.encodeToJsonElement(mapping).jsonObject,
            ).forEach { (key, value) -> seed.setting(1L, key, value, "fiscal golden") }
        }
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    private companion object {
        const val START = "2026-03-01"
        const val END = "2026-03-31"
        val DATEV_KEYS = listOf(ConfigKey.DATEV_XML_CONFIG, ConfigKey.DATEV_ACCOUNT_MAPPING)
    }
}
