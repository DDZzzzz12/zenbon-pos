package org.example.project.features.fiscalgolden

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.core.domain.dto.export.DatevExportStatisticsDto
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.db.Transactor
import org.example.project.features.document.domain.service.DocumentKassenbuchLinkResolver
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.kassenbuch.domain.CashBookCloseStatusResolver
import org.example.project.features.kassenbuch.domain.service.CashBookCloseService
import org.example.project.features.kassenbuch.domain.service.CashBookService
import org.example.project.features.kassenbuch.domain.service.DatevXmlExportService
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.features.kassenbuch.mapper.toKassenbuchEntryResponseDto
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestSql
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The `kassenbuch-reads` goldens of the fiscal characterisation, taken over one run of
 * [FiscalGoldenScenario] at `2026-03-04T08:00`: what the read-only Kassenbuch, cash-book,
 * cash-book-close, DATEV-statistics and document-view services answer about the scenario's day, as
 * the DTOs they return. Recorded on the start code of the reads' move to records, so the move must
 * reproduce every byte: the ordering of entries sharing one `created_at`, the decimal scale on the
 * wire (`200.0000`, `-11.9000`) and the document links.
 *
 * Every DTO is encoded with one fixed [goldenJson]; the texts then go through one [GoldenNormalizer]
 * in a fixed order, so the UUID tokens are numbered the same way on every run: N1 (UUIDs) and N2
 * (document root) on every text, and on the document DTOs only (lead ruling 5 of fiscal slice 3) N6
 * on `filename`/`monthFolder` and N8 on `uploadedAt`/`fileSize`/`formattedFileSize` of a document
 * generated during the run ([GoldenNormalizer.normalizeDocumentJson]).
 */
@Tag("testdb")
class FiscalKassenbuchReadGoldenTest {
    @TempDir
    lateinit var docRoot: File

    /** The scenario's database, set by each case from its result. */
    private lateinit var sql: TestSql

    @Test
    fun `kassenbuch reads match the goldens`() =
        FiscalGoldenScenario(docRoot).app { _, result ->
            sql = result.sql
            val normalizer = GoldenNormalizer(docRoot.absolutePath, result.runDate, result.runStart)
            val texts = reads()
            val bytes = documentBytes()
            val normalized =
                texts.mapValues { (name, text) ->
                    normalizer.normalize(if (name.endsWith(".json")) maskDocuments(text, normalizer, bytes) else text)
                }
            GoldenFiles.assertAll(normalized.map { (name, text) -> { GoldenFiles.assertText("$DIR/$name", text) } })
        }

    @Test
    fun `read landmarks`() =
        FiscalGoldenScenario(docRoot).app { _, result ->
            sql = result.sql
            val kassenbuch = koin<KassenbuchService>()

            val history = kassenbuch.getEntryHistory("2026-03-01", "2026-03-31", false, null)
            // createdAt DESC, id DESC: the next day's two entries, then the closing's three at 22:00 (18, 17, 16),
            // the transfer legs at 16:40 (14, 13) and the Storno pair at 16:10 (11, 10).
            assertEquals(
                listOf(20L, 19L, 18L, 17L, 16L, 15L, 14L, 13L, 12L, 11L, 10L, 9L, 8L, 7L, 6L, 5L, 4L, 3L, 2L, 1L),
                history.map { it.headerId },
                "history order",
            )

            assertEquals(14L, kassenbuch.getGroupedEntryDetail(13).counterpartyHeaderId, "entry 13's counter-leg")
            assertEquals("2026-03-0003", kassenbuch.getGroupedEntryDetail(10).correctsBelegNr, "entry 10 corrects")
            assertTrue(kassenbuch.getEntryHistory("2026-03-01", "2026-03-31", true, null).isEmpty(), "unlinked history")
            assertTrue(2L in kassenbuch.searchEntries("BÜRO", null, 100).map { it.headerId }, "BÜRO finds entry 2")
            // The service prints the balance with `toDecimalString()`, which drops trailing zeros (the column holds 385.0500).
            assertEquals("385.05", kassenbuch.getCurrentBalance(result.tresorId), "Tresor balance")
        }

    /** Every golden of the directory, by file name, in the order the normalizer sees them. */
    private suspend fun reads(): Map<String, String> {
        val texts = linkedMapOf<String, String>()
        kassenbuchReads(texts)
        cashBookReads(texts)
        datevAndDocumentReads(texts)
        return texts
    }

    private suspend fun kassenbuchReads(texts: MutableMap<String, String>) {
        val kassenbuch = koin<KassenbuchService>()
        val summaries = ListSerializer(KassenbuchDto.KassenbuchGroupedSummaryDto.serializer())
        texts["history-all.json"] = encode(summaries, kassenbuch.getEntryHistory("2026-03-01", "2026-03-31", false, null))
        texts["history-ladenkasse.json"] = encode(summaries, kassenbuch.getEntryHistory("2026-03-01", "2026-03-31", false, 2L))
        texts["history-unlinked.json"] = encode(summaries, kassenbuch.getEntryHistory("2026-03-01", "2026-03-31", true, null))
        texts["history-edge.json"] = encode(summaries, kassenbuch.getEntryHistory("2026-03-03", "2026-03-03", false, null))
        texts["recent-5.json"] = encode(summaries, kassenbuch.getRecentEntries(5, null))
        texts["search-geldtransit.json"] = encode(summaries, kassenbuch.searchEntries("geldtransit", null, 100))
        texts["search-upper.json"] = encode(summaries, kassenbuch.searchEntries("BÜRO", null, 100))
        texts["search-tresor-only.json"] = encode(summaries, kassenbuch.searchEntries("geldtransit", listOf(1L), 100))
        HEADER_IDS.forEach { id ->
            texts["entry-$id.json"] = encode(KassenbuchDto.KassenbuchEntryResponseDto.serializer(), kassenbuch.getEntryById(id))
        }
        HEADER_IDS.forEach { id ->
            texts["detail-$id.json"] = encode(KassenbuchDto.KassenbuchGroupedDetailDto.serializer(), kassenbuch.getGroupedEntryDetail(id))
        }
        val balances = linkedMapOf<String, String>()
        balances["getCurrentBalance(null)"] = kassenbuch.getCurrentBalance(null)
        balances["getCurrentBalance(1)"] = kassenbuch.getCurrentBalance(1L)
        balances["getCurrentBalance(2)"] = kassenbuch.getCurrentBalance(2L)
        balances["getFiscalBookBalanceAt(2026-03-02T16:40)"] =
            kassenbuch.getFiscalBookBalanceAt(LocalDateTime.parse("2026-03-02T16:40")).toPlainString()
        balances["getFiscalBookBalanceAt(2026-03-03T00:00)"] =
            kassenbuch.getFiscalBookBalanceAt(LocalDateTime.parse("2026-03-03T00:00")).toPlainString()
        texts["balances.json"] = encode(MapSerializer(String.serializer(), String.serializer()), balances)
        val window = kassenbuch.findFiscalBookEntriesInWindow(LocalDateTime.parse("2026-03-02T00:00"), LocalDateTime.parse("2026-03-03T00:00"))
        texts["window.json"] =
            encode(ListSerializer(KassenbuchDto.KassenbuchEntryResponseDto.serializer()), window.map { it.toKassenbuchEntryResponseDto() })
    }

    private suspend fun cashBookReads(texts: MutableMap<String, String>) {
        val books = koin<CashBookService>()
        texts["cashbooks.json"] = encode(ListSerializer(CashBookDto.ResponseDto.serializer()), books.list(true))
        texts["signing-candidates.json"] =
            encode(ListSerializer(CashBookDto.SigningTerminalCandidateDto.serializer()), books.signingTerminalCandidates(2L))

        val closes = koin<CashBookCloseService>()
        texts["close-history-tresor.json"] = encode(ListSerializer(CashBookDto.CloseResponseDto.serializer()), closes.closeHistory(1L))
        texts["close-preview-tresor.json"] =
            try {
                encode(CashBookDto.ClosePreviewDto.serializer(), closes.preview(1L))
            } catch (refusal: PosException) {
                val body = linkedMapOf("code" to refusal.code.name, "message" to (refusal.message ?: ""))
                encode(MapSerializer(String.serializer(), String.serializer()), body)
            }

        val resolver = CashBookCloseStatusResolver(koin(), koin(), koin())
        texts["close-status.txt"] =
            koin<Transactor>().run {
                listOf(
                    resolver.lastClose(1L),
                    resolver.lastClose(2L),
                    resolver.openPeriod(1L),
                ).joinToString("") { "$it\n" }
            }
    }

    private suspend fun datevAndDocumentReads(texts: MutableMap<String, String>) {
        val datev = koin<DatevXmlExportService>()
        val statistics = linkedMapOf<String, DatevExportStatisticsDto>()
        statistics["all books"] = datev.getStatistics("2026-03-01", "2026-03-31", null)
        statistics["book 1"] = datev.getStatistics("2026-03-01", "2026-03-31", listOf(1L))
        texts["datev-statistics.json"] = encode(MapSerializer(String.serializer(), DatevExportStatisticsDto.serializer()), statistics)

        val documents = koin<DocumentManagementService>()
        val views = linkedMapOf<String, List<DocumentDto.DocumentResponseDto>>()
        views["getDocumentById"] = DOCUMENT_IDS.map { documents.getDocumentById(it) }
        views["getUnlinkedDocuments(limit = 200)"] = documents.getUnlinkedDocuments(limit = 200)
        texts["document-views.json"] =
            encode(MapSerializer(String.serializer(), ListSerializer(DocumentDto.DocumentResponseDto.serializer())), views)

        val linked = koin<DocumentKassenbuchLinkResolver>().let { resolver -> koin<Transactor>().run { resolver.linkedAmong(DOCUMENT_IDS) } }
        texts["ap-linked-among.json"] = encode(ListSerializer(Long.serializer()), linked.sorted())
    }

    /**
     * N6 and N8 on every document DTO of [json] (an object with a `filename` and a `downloadUrl` of
     * `/api/documents/<id>/file`: `DocumentResponseDto`, `DocumentSummaryDto`, `linkedDocument`), with
     * [bytes] of the file the document's row names; every other value is left as it is.
     */
    private fun maskDocuments(
        json: String,
        normalizer: GoldenNormalizer,
        bytes: Map<Long, ByteArray>,
    ): String {
        fun walk(element: JsonElement): JsonElement =
            when (element) {
                is JsonObject -> {
                    val id = documentIdOf(element)
                    if (id != null) normalizer.normalizeDocumentJson(element, bytes[id]) else JsonObject(element.mapValues { walk(it.value) })
                }
                is JsonArray -> JsonArray(element.map(::walk))
                else -> element
            }
        return goldenJson.encodeToString(JsonElement.serializer(), walk(Json.parseToJsonElement(json))) + "\n"
    }

    private fun documentIdOf(element: JsonObject): Long? {
        if ("filename" !in element) return null
        val url = (element["downloadUrl"] as? JsonPrimitive)?.contentOrNull ?: return null
        return DOWNLOAD_URL
            .matchEntire(url)
            ?.groupValues
            ?.get(1)
            ?.toLong()
    }

    /** The bytes of every stored document's file, by document id (rows whose file is missing are left out). */
    private fun documentBytes(): Map<Long, ByteArray> =
        sql
            .rows("SELECT id, file_path FROM documents")
            .mapNotNull { row ->
                val path = row.getValue("file_path") as String
                val file = File(path).takeIf { it.isAbsolute } ?: File(docRoot, path)
                file.takeIf { it.isFile }?.let { (row.getValue("id") as Number).toLong() to it.readBytes() }
            }.toMap()

    private fun <T> encode(
        serializer: KSerializer<T>,
        value: T,
    ): String = goldenJson.encodeToString(serializer, value) + "\n"

    private inline fun <reified T : Any> koin(): T = GlobalContext.get().get()

    private companion object {
        const val DIR = "kassenbuch-reads"

        val DOWNLOAD_URL = Regex("/api/documents/([0-9]+)/file")

        /** Every `kassenbuch_header` row of the scenario (`rows/kassenbuch_header.txt`). */
        val HEADER_IDS = (1L..20L).toList()

        /** Every `documents` row of the scenario (`rows/documents.txt`). */
        val DOCUMENT_IDS = (1L..21L).toList()

        val goldenJson =
            Json {
                prettyPrint = true
                encodeDefaults = true
            }
    }
}
