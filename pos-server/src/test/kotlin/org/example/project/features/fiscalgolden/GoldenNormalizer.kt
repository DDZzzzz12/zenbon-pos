package org.example.project.features.fiscalgolden

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.example.project.BuildConfig
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * The text rewrites the fiscal goldens allow (N1, N2, N6, N7 and N9 of the fiscal slice-1 plan; N3–N5
 * are applied by the golden tests themselves); one instance per scenario run, shared by every golden
 * file of that run.
 *
 * - N1: a canonical UUID becomes `<uuid#n>`, numbered by first appearance across the run. The
 *   mapping is a bijection, so two rows sharing an id still share a token and a row pointing at
 *   another id still differs.
 * - N2: the scenario's document root (a JUnit temporary directory) becomes `<docroot>`; the path
 *   below it is kept.
 * - N6 ([normalizeDocumentName]), applied only to the `filename` and `file_path` of the `documents`
 *   dump, never to other text: a generated PDF is named and filed by the wall clock and by its bytes
 *   (`PdfFileStore.write` → `FileStorageHelper.generateFilename`/`generateRelativePath`).
 *   - (a) The wall-clock date the run started on ([runDate], system zone) and the day after it (a run
 *     crossing midnight) become `<rundate>` in the `yyyy-MM-dd` spelling of the name, and their
 *     `yyyy-MM` folder segment becomes `/<runmonth>/`. The dates are computed from the system clock,
 *     never matched by a generic date pattern, so a scenario-clock date (`2026-03-02`, the booking
 *     data) is never masked. That wall-clock date is when the file was written, not what was booked.
 *   - (b) In a name ending `_<4 hex>.pdf`, the 4 hex become `<pdfhash4>` only if the file's bytes
 *     are a PDF (`%PDF-`) and the 4 hex are the first four of their SHA-256, i.e. exactly the content
 *     hash prefix `PdfFileStore` puts there. Those bytes differ on every run (PDFBox writes a
 *     wall-clock `/ID` and dates); the PDF's content is pinned by N4 in the export goldens.
 *   The rest of the name (type, Beleg number, `STORNO`, Z-Bon number) and the type folder are kept.
 *   Fiscal slice 3, lead ruling 5: in the `kassenbuch-reads` goldens N6 also applies to the `filename`
 *   and `monthFolder` of a document DTO ([normalizeDocumentJson]); a `monthFolder` (`yyyy-MM`) equal
 *   to the month of the run date or of the day after becomes `<runmonth>` ([normalizeMonthFolder]).
 * - N7, applied only by the DATEV export golden to the two places a DATEV file stamps its own
 *   creation with the wall clock (`LocalDateTime.now()`, not the shop clock), never to other text:
 *   - [maskExtfCreated]: field 6 ("Erzeugt am", `yyyyMMddHHmmssSSS`) of line 1, the EXTF header, of an
 *     `EXTF_Buchungsstapel.csv` (`DatevBuchungsstapelMetadataHeader`);
 *   - [maskDocumentXmlCreated]: the `archive/header/date` element (`yyyy-MM-ddTHH:mm:ss`) of a DATEV
 *     `document.xml` (`DatevXmlDocumentGenerator`, `DatevBeleglinkDocumentGenerator`), located by that
 *     path at the top of the file, not any other `<date>`.
 *   Each becomes `<export-created>` only if it parses as a timestamp inside
 *   [[runStart] − 1 min, wall clock now + 1 min]. It is when the file was written, not booking data:
 *   every booking date of the scenario is on the scenario clock (2026-03-…), so it lies outside that
 *   window and is never masked, and a stamp outside the window (or of the wrong shape) stays and shows
 *   in the golden. The rest of the header line (Berater, Mandant, period, SKR) stays pinned.
 * - N8, applied only by the `kassenbuch-reads` golden to a document DTO ([normalizeDocumentJson]):
 *   a document whose `uploadedAt` (ISO local date-time) lies in the same window as N7's was generated
 *   during the run on the wall clock (`PdfFileStore.write`), not seeded on the scenario clock. Its
 *   `uploadedAt` becomes `<run-uploaded>`. Its `fileSize` and `formattedFileSize` become
 *   `<run-filesize>` only when its bytes are rendered anew on every run, i.e. when its `filename`
 *   carries their content hash (the N6(b) test): a document stored during the run from bytes that do
 *   not change (the copy of a seeded receipt a correction files) keeps its size literal. An
 *   `uploadedAt` outside the window (every receipt seeded on the scenario clock, or a wrong
 *   timestamp) leaves all three literal.
 * - N9, applied by [normalize] to every text: a field whose whole value is the running build's
 *   version ([appVersion], `BuildConfig.APP_VERSION`) becomes `<app-version>`. The Z-Bon's
 *   Stammdaten snapshot and the DSFinV-K `cashregister.csv` stamp the software version, so without
 *   it every release bump would move the goldens. "Whole field" means bounded by a line edge, `|`,
 *   `;`, `"` or a tab on both sides, so a version-shaped substring inside a longer value (an amount,
 *   a Beleg-Nr) is never masked, and any other value in that field still shows in the golden.
 */
class GoldenNormalizer(
    private val docRoot: String? = null,
    /** The wall-clock date the run started on; null disables N6 (a). */
    private val runDate: LocalDate? = null,
    /** The wall-clock time the run started at (system zone); null disables N7. */
    private val runStart: LocalDateTime? = null,
    /** The wall clock N7's window ends at (plus one minute); replaceable for the rule's own tests. */
    private val wallNow: () -> LocalDateTime = LocalDateTime::now,
    /** The build version N9 masks; replaceable for the rule's own tests. */
    private val appVersion: String = BuildConfig.APP_VERSION,
) {
    private val appVersionField =
        Regex("(?<=^|[|;\"\t])" + Regex.escape(appVersion) + "(?=$|[|;\"\t\r])", RegexOption.MULTILINE)

    private val tokens = LinkedHashMap<String, String>()

    /**
     * N6 on one `documents.filename` / `documents.file_path` value. [pdfBytes] are the bytes of the
     * file the row names, or null when it cannot be read (then the hash is kept, and the golden shows it).
     */
    fun normalizeDocumentName(
        value: String,
        pdfBytes: ByteArray?,
    ): String = maskRunDates(maskPdfHash(value, pdfBytes))

    private fun maskPdfHash(
        value: String,
        pdfBytes: ByteArray?,
    ): String {
        if (!carriesContentHash(value, pdfBytes)) return value
        return value.replaceRange(PDF_HASH_SUFFIX.find(value)!!.range, "_<pdfhash4>.pdf")
    }

    /**
     * [value] ends `_<4 hex>.pdf` and the 4 hex are the first four of the SHA-256 of [pdfBytes], a
     * PDF: the name `PdfFileStore` gives a PDF it rendered, whose bytes are new on every run.
     */
    private fun carriesContentHash(
        value: String,
        pdfBytes: ByteArray?,
    ): Boolean {
        val match = PDF_HASH_SUFFIX.find(value) ?: return false
        if (pdfBytes == null || !pdfBytes.isPdf()) return false
        return sha256Hex(pdfBytes).startsWith(match.groupValues[1].lowercase())
    }

    private fun maskRunDates(value: String): String {
        val day = runDate ?: return value
        return listOf(day, day.plusDays(1)).fold(value) { text, date ->
            text
                .replace(date.toString(), "<rundate>")
                .replace("/${YearMonth.from(date)}/", "/<runmonth>/")
        }
    }

    /** N6 on a document DTO's `monthFolder`: the month of the run date or of the day after becomes `<runmonth>`. */
    fun normalizeMonthFolder(value: String): String {
        val day = runDate ?: return value
        return if (listOf(day, day.plusDays(1)).any { YearMonth.from(it).toString() == value }) RUN_MONTH else value
    }

    /**
     * N6 and N8 on one document DTO (`DocumentResponseDto`, `DocumentSummaryDto`) as JSON: N6 on its
     * `filename` (with [pdfBytes], the bytes of the file its row names) and `monthFolder`, N8 on
     * `uploadedAt` and, for a PDF rendered during the run, `fileSize` and `formattedFileSize`. Every
     * other field is returned unchanged.
     */
    fun normalizeDocumentJson(
        document: JsonObject,
        pdfBytes: ByteArray?,
    ): JsonObject {
        val generated = (document["uploadedAt"] as? JsonPrimitive)?.contentOrNull?.let(::isRunUpload) == true
        val filename = (document["filename"] as? JsonPrimitive)?.contentOrNull
        val rendered = generated && filename != null && carriesContentHash(filename, pdfBytes)
        return JsonObject(
            document.mapValues { (key, value) ->
                val text = (value as? JsonPrimitive)?.contentOrNull
                when {
                    text == null -> value
                    key == "filename" -> JsonPrimitive(normalizeDocumentName(text, pdfBytes))
                    key == "monthFolder" -> JsonPrimitive(normalizeMonthFolder(text))
                    generated && key == "uploadedAt" -> JsonPrimitive(RUN_UPLOADED)
                    rendered && (key == "fileSize" || key == "formattedFileSize") -> JsonPrimitive(RUN_FILE_SIZE)
                    else -> value
                }
            },
        )
    }

    /** N8's test: [stamp] is an ISO local date-time inside N7's wall-clock window of this run. */
    fun isRunUpload(stamp: String): Boolean = inWindow(stamp, XML_STAMP_FORMAT)

    /** N7 on an `EXTF_Buchungsstapel.csv`: field 6 of its line 1 when it is an in-window creation stamp. */
    fun maskExtfCreated(bytes: ByteArray): ByteArray {
        val text = String(bytes, Charsets.ISO_8859_1)
        val lineEnd = text.indexOf('\n').let { if (it < 0) text.length else it }
        // Fields 1-5 of an EXTF header (`"EXTF";700;21;"Buchungsstapel";13`) hold no `;`, so field 6 starts after five of them.
        val fields = text.substring(0, lineEnd).split(";", limit = 7)
        if (fields.size < 7 || fields[0] != "\"EXTF\"") return bytes
        val stamp = fields[5]
        if (!EXTF_STAMP.matches(stamp) || !inWindow(stamp, EXTF_STAMP_FORMAT)) return bytes
        val start = fields.take(5).sumOf { it.length + 1 }
        return text.replaceRange(start, start + stamp.length, EXPORT_CREATED).toByteArray(Charsets.ISO_8859_1)
    }

    /** N7 on a DATEV `document.xml`: its `archive/header/date` when it is an in-window creation stamp. */
    fun maskDocumentXmlCreated(bytes: ByteArray): ByteArray {
        val text = String(bytes, Charsets.ISO_8859_1)
        val match = DOCUMENT_HEADER_DATE.find(text) ?: return bytes
        val stamp = match.groups[2]!!
        if (!inWindow(stamp.value, XML_STAMP_FORMAT)) return bytes
        return text.replaceRange(stamp.range, EXPORT_CREATED).toByteArray(Charsets.ISO_8859_1)
    }

    private fun inWindow(
        stamp: String,
        format: DateTimeFormatter,
    ): Boolean {
        val start = runStart ?: return false
        val at =
            try {
                LocalDateTime.parse(stamp, format)
            } catch (_: DateTimeParseException) {
                return false
            }
        return !at.isBefore(start.minusMinutes(1)) && !at.isAfter(wallNow().plusMinutes(1))
    }

    private fun ByteArray.isPdf(): Boolean = size >= PDF_MAGIC.size && PDF_MAGIC.indices.all { this[it] == PDF_MAGIC[it] }

    private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * [normalize] of a file's bytes read as ISO-8859-1, which maps every byte to one char and back, so
     * CRLF and any non-ASCII byte survive whatever the file's encoding; N1/N2 match ASCII only.
     */
    fun normalizeBytes(bytes: ByteArray): ByteArray = normalize(String(bytes, Charsets.ISO_8859_1)).toByteArray(Charsets.ISO_8859_1)

    fun normalize(text: String): String {
        val rooted = docRoot?.let { text.replace(it, "<docroot>") } ?: text
        val versioned = appVersionField.replace(rooted, APP_VERSION_TOKEN)
        return UUID.replace(versioned) { match -> tokenOf(match.value.lowercase()) }
    }

    @Synchronized
    private fun tokenOf(uuid: String): String = tokens.getOrPut(uuid) { "<uuid#${tokens.size + 1}>" }

    private companion object {
        const val APP_VERSION_TOKEN = "<app-version>"
        const val EXPORT_CREATED = "<export-created>"
        const val RUN_MONTH = "<runmonth>"
        const val RUN_UPLOADED = "<run-uploaded>"
        const val RUN_FILE_SIZE = "<run-filesize>"
        val EXTF_STAMP = Regex("[0-9]{17}")
        val EXTF_STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS")
        val XML_STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE_TIME

        /** The first element of the `archive` root's first child `header`, anchored at the top of the file. */
        val DOCUMENT_HEADER_DATE = Regex("^(<\\?xml[^>]*\\?>\\s*<archive\\b[^>]*>\\s*<header>\\s*<date>)([^<]*)</date>")
        val PDF_HASH_SUFFIX = Regex("_([0-9a-fA-F]{4})\\.pdf$")
        val PDF_MAGIC = "%PDF-".toByteArray(Charsets.US_ASCII)
        val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    }
}
