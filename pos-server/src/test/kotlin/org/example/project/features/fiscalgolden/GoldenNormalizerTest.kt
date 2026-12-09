package org.example.project.features.fiscalgolden

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** The normalisation rules of the fiscal goldens may not merge what differs, nor touch what is fiscal text. */
class GoldenNormalizerTest {
    @Test
    fun `N9 masks the app version only as a whole field`() {
        val normalizer = GoldenNormalizer(appVersion = "1.2.4")
        assertEquals("1|Zenbon POS|<app-version>\n", normalizer.normalize("1|Zenbon POS|1.2.4\n"))
        assertEquals("\"SN-1\";\"<app-version>\";\"EUR\"\r\n", normalizer.normalize("\"SN-1\";\"1.2.4\";\"EUR\"\r\n"))
        assertEquals("<app-version>|x", normalizer.normalize("1.2.4|x"))
        listOf("11.2.4|x", "1.2.45|x", "1.2.4.1|x", "v1.2.4|x", "1x2y4|x", "1|1.2.3|x").forEach { value ->
            assertEquals(value, normalizer.normalize(value))
        }
    }

    @Test
    fun `distinct UUIDs get distinct tokens and a repeated UUID the same token`() {
        val normalizer = GoldenNormalizer()

        val actual =
            normalizer.normalize(
                "a 1b4e28ba-2fa1-11d2-883f-0016d3cca427 b 6fa459ea-ee8a-3ca4-894e-db77e160355e c 1B4E28BA-2FA1-11D2-883F-0016D3CCA427",
            )

        assertEquals("a <uuid#1> b <uuid#2> c <uuid#1>", actual)
    }

    @Test
    fun `text without a UUID is unchanged`() {
        assertEquals("Beleg^25.00_0.00^15.00:Bar", GoldenNormalizer().normalize("Beleg^25.00_0.00^15.00:Bar"))
    }

    @Test
    fun `the doc root becomes a token`() {
        val normalizer = GoldenNormalizer(docRoot = "/tmp/junit123/docs")

        assertEquals("<docroot>/eigenbeleg/x.pdf", normalizer.normalize("/tmp/junit123/docs/eigenbeleg/x.pdf"))
    }

    @Test
    fun `N6 masks the run date, the day after and their month folder`() {
        val normalizer = GoldenNormalizer(runDate = LocalDate.parse("2026-11-30"))

        assertEquals(
            "EIGENBELEGE/<runmonth>/Eigenbeleg_Nr2026-03-0012_<rundate>_c95a.pdf",
            normalizer.normalizeDocumentName("EIGENBELEGE/2026-11/Eigenbeleg_Nr2026-03-0012_2026-11-30_c95a.pdf", pdfBytes = null),
        )
        assertEquals(
            "RECEIPT/<runmonth>/receipt_<rundate>_copy-3.pdf",
            normalizer.normalizeDocumentName("RECEIPT/2026-12/receipt_2026-12-01_copy-3.pdf", pdfBytes = null),
        )
    }

    @Test
    fun `N6 never masks a scenario-clock date or another wall-clock date`() {
        val normalizer = GoldenNormalizer(runDate = LocalDate.parse("2026-11-13"))

        listOf(
            "receipt_2026-03-02_copy-3.pdf",
            "2026/03/beleg-1.pdf",
            "EIGENBELEGE/2026-03/Eigenbeleg_Nr2026-03-0003_2026-03-02.pdf",
            "receipt_2026-11-15_copy-3.pdf",
            "X/2026-10/receipt_2026-11-12_copy-3.pdf",
        ).forEach { value -> assertEquals(value, normalizer.normalizeDocumentName(value, pdfBytes = null)) }
    }

    @Test
    fun `N6 masks the hash suffix only when it is the prefix of the PDF bytes' SHA-256`() {
        val normalizer = GoldenNormalizer()
        val pdf = "%PDF-1.4 generated".toByteArray()
        val hash4 = sha256(pdf).take(4)
        val other = if (hash4 == "0000") "1111" else "0000"

        assertEquals("ZBon_Nr1_2026-11-13_<pdfhash4>.pdf", normalizer.normalizeDocumentName("ZBon_Nr1_2026-11-13_$hash4.pdf", pdf))
        assertEquals("ZBon_Nr1_2026-11-13_$other.pdf", normalizer.normalizeDocumentName("ZBon_Nr1_2026-11-13_$other.pdf", pdf))
        assertEquals("ZBon_Nr1_2026-11-13_$hash4.pdf", normalizer.normalizeDocumentName("ZBon_Nr1_2026-11-13_$hash4.pdf", pdfBytes = null))
        val notPdf = "generated".toByteArray()
        val notPdfHash4 = sha256(notPdf).take(4)
        assertEquals("x_$notPdfHash4.pdf", normalizer.normalizeDocumentName("x_$notPdfHash4.pdf", notPdf))
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `N7 masks an in-window EXTF creation stamp and keeps the rest of the header`() {
        val csv = extf("20261113173140348")

        val masked = String(n7().maskExtfCreated(csv), Charsets.ISO_8859_1)

        assertEquals(String(extf("<export-created>"), Charsets.ISO_8859_1), masked)
    }

    @Test
    fun `N7 keeps a booking date in the position of the EXTF stamp`() {
        val csv = extf("20260302080000000")

        assertContentEquals(csv, n7().maskExtfCreated(csv))
    }

    @Test
    fun `N7 masks only the header date of a DATEV document xml`() {
        val xml =
            """<?xml version="1.0" encoding="UTF-8"?>
            |<archive xmlns="http://xml.datev.de/bedi/tps/document/v06.0" version="6.0">
            |  <header>
            |    <date>2026-11-13T17:31:40</date>
            |  </header>
            |  <content><document><date>2026-11-13T17:31:40</date><date>2026-03-02T08:00:00</date></document></content>
            |</archive>
            |
            """.trimMargin()

        val masked = String(n7().maskDocumentXmlCreated(xml.toByteArray(Charsets.ISO_8859_1)), Charsets.ISO_8859_1)

        assertEquals(xml.replaceFirst("<date>2026-11-13T17:31:40</date>", "<date><export-created></date>"), masked)
    }

    @Test
    fun `N7 keeps a booking date in the header date of a DATEV document xml`() {
        val xml = "<?xml version=\"1.0\"?>\n<archive version=\"6.0\">\n<header><date>2026-03-02T08:00:00</date></header></archive>"

        assertEquals(xml, String(n7().maskDocumentXmlCreated(xml.toByteArray(Charsets.ISO_8859_1)), Charsets.ISO_8859_1))
    }

    @Test
    fun `N7 masks an EXTF stamp on either edge of the window, both inclusive`() {
        listOf("20261113172900000", "20261113173600000").forEach { stamp ->
            assertEquals(String(extf("<export-created>"), Charsets.ISO_8859_1), String(n7().maskExtfCreated(extf(stamp)), Charsets.ISO_8859_1), stamp)
        }
    }

    @Test
    fun `N7 keeps an EXTF stamp 1 ms outside either edge of the window`() {
        listOf("20261113172859999", "20261113173600001").forEach { stamp -> assertContentEquals(extf(stamp), n7().maskExtfCreated(extf(stamp)), stamp) }
    }

    @Test
    fun `N7 keeps a 17-digit EXTF value that is no timestamp`() {
        val csv = extf("20261313173140348")

        assertContentEquals(csv, n7().maskExtfCreated(csv))
    }

    @Test
    fun `N7 keeps a stamp whose line 1 is not an EXTF header`() {
        val csv = String(extf("20261113173140348"), Charsets.ISO_8859_1).replaceFirst("\"EXTF\"", "\"DTVF\"").toByteArray(Charsets.ISO_8859_1)

        assertContentEquals(csv, n7().maskExtfCreated(csv))
    }

    @Test
    fun `N7 is off without a run start`() {
        val off = GoldenNormalizer(wallNow = { LocalDateTime.parse("2026-11-13T17:35:00") })

        assertContentEquals(extf("20261113173140348"), off.maskExtfCreated(extf("20261113173140348")))
        assertContentEquals(headerXml("2026-11-13T17:31:40"), off.maskDocumentXmlCreated(headerXml("2026-11-13T17:31:40")))
    }

    @Test
    fun `N7 masks a document xml header date on either edge of the window`() {
        listOf("2026-11-13T17:29:00", "2026-11-13T17:36:00").forEach { stamp ->
            assertContentEquals(headerXml("<export-created>"), n7().maskDocumentXmlCreated(headerXml(stamp)), stamp)
        }
    }

    @Test
    fun `N7 keeps a document xml header date just outside the window or unparsable`() {
        listOf("2026-11-13T17:28:59", "2026-11-13T17:36:01", "2026-13-13T17:31:40").forEach { stamp ->
            assertContentEquals(headerXml(stamp), n7().maskDocumentXmlCreated(headerXml(stamp)), stamp)
        }
    }

    @Test
    fun `N7 keeps an in-window date outside the header when the header has none`() {
        val xml =
            (
                "<?xml version=\"1.0\"?>\n<archive version=\"6.0\">\n<header><description>x</description></header>" +
                    "<content><document><date>2026-11-13T17:31:40</date></document></content></archive>"
            ).toByteArray(Charsets.ISO_8859_1)

        assertContentEquals(xml, n7().maskDocumentXmlCreated(xml))
    }

    @Test
    fun `N6 on a document DTO masks the run month folder and the run date and hash of the filename`() {
        val pdf = "%PDF-1.4 generated".toByteArray()
        val hash4 = sha256(pdf).take(4)
        val document = documentDto("ZBon_Nr1_2026-11-30_$hash4.pdf", "2026-11", uploadedAt = "2026-03-02T09:00")

        val masked = n8().normalizeDocumentJson(document, pdf)

        assertEquals(
            documentDto("ZBon_Nr1_<rundate>_<pdfhash4>.pdf", "<runmonth>", uploadedAt = "2026-03-02T09:00"),
            masked,
        )
        assertEquals("<runmonth>", n8().normalizeMonthFolder("2026-12"), "the day after the run date is in December")
    }

    @Test
    fun `N6 on a document DTO keeps a wrong hash, a scenario-clock date and another month`() {
        val pdf = "%PDF-1.4 generated".toByteArray()
        val other = if (sha256(pdf).take(4) == "0000") "1111" else "0000"
        val document = documentDto("Eigenbeleg_Nr2026-03-0012_2026-03-02_$other.pdf", "2026-03", uploadedAt = "2026-03-02T09:00")

        assertEquals(document, n8().normalizeDocumentJson(document, pdf))
        listOf("2026-03", "2026-10", "2027-01", "11-2026").forEach { assertEquals(it, n8().normalizeMonthFolder(it), it) }
        assertEquals("2026-11", GoldenNormalizer().normalizeMonthFolder("2026-11"), "N6 is off without a run date")
    }

    @Test
    fun `N8 masks uploadedAt, fileSize and formattedFileSize of a PDF rendered inside the run window`() {
        val pdf = "%PDF-1.4 rendered".toByteArray()
        val hash4 = sha256(pdf).take(4)
        listOf("2026-11-13T17:29:00", "2026-11-13T17:31:40.123456", "2026-11-13T17:36").forEach { stamp ->
            val masked = n8().normalizeDocumentJson(documentDto("ZBon_Nr1_2026-11-30_$hash4.pdf", "2026-03", uploadedAt = stamp), pdf)

            assertEquals(
                documentDto(
                    "ZBon_Nr1_<rundate>_<pdfhash4>.pdf",
                    "2026-03",
                    uploadedAt = "<run-uploaded>",
                    fileSize = JsonPrimitive("<run-filesize>"),
                    formatted = "<run-filesize>",
                ),
                masked,
                stamp,
            )
        }
    }

    @Test
    fun `N8 keeps the size of a document stored during the run from bytes that do not change`() {
        val copy = "%PDF-1.4 beleg-3.pdf".toByteArray()
        val other = if (sha256(copy).take(4) == "0000") "1111" else "0000"
        listOf("copy-of-beleg-3.pdf", "Eigenbeleg_Nr2026-03-0012_2026-11-30_$other.pdf").forEach { name ->
            val masked = n8().normalizeDocumentJson(documentDto(name, "2026-03", uploadedAt = "2026-11-13T17:31:40"), copy)

            assertEquals(JsonPrimitive("<run-uploaded>"), masked["uploadedAt"], name)
            assertEquals(JsonPrimitive(1366), masked["fileSize"], name)
            assertEquals(JsonPrimitive("1.3 KB"), masked["formattedFileSize"], name)
        }
    }

    @Test
    fun `N8 never masks outside the window, without a run start, or any other field`() {
        listOf("2026-03-02T09:00", "2026-11-13T17:28:59.999999", "2026-11-13T17:36:00.000001", "2026-13-13T17:31:40", "gestern").forEach { stamp ->
            val document = documentDto("beleg-1.pdf", "2026-03", uploadedAt = stamp)
            assertEquals(document, n8().normalizeDocumentJson(document, pdfBytes = null), stamp)
        }
        val inWindow = documentDto("beleg-1.pdf", "2026-03", uploadedAt = "2026-11-13T17:31:40")
        assertEquals(inWindow, GoldenNormalizer(wallNow = { LocalDateTime.parse("2026-11-13T17:35:00") }).normalizeDocumentJson(inWindow, null))

        val withOthers =
            JsonObject(
                inWindow +
                    mapOf(
                        "updatedAt" to JsonPrimitive("2026-11-13T17:31:40"),
                        "uploadedBy" to JsonPrimitive("2026-11-13T17:31:40"),
                        "id" to JsonPrimitive(19),
                    ),
            )
        val masked = n8().normalizeDocumentJson(withOthers, pdfBytes = null)
        listOf("updatedAt", "uploadedBy", "id", "downloadUrl", "fileType").forEach { key -> assertEquals(withOthers[key], masked[key], key) }
    }

    /** A `DocumentResponseDto` as JSON with the fields N6/N8 look at, plus two they never touch. */
    private fun documentDto(
        filename: String,
        monthFolder: String,
        uploadedAt: String,
        fileSize: JsonPrimitive = JsonPrimitive(1366),
        formatted: String = "1.3 KB",
    ) = JsonObject(
        linkedMapOf(
            "filename" to JsonPrimitive(filename),
            "fileType" to JsonPrimitive("ZBON_REPORT"),
            "fileSize" to fileSize,
            "uploadedAt" to JsonPrimitive(uploadedAt),
            "downloadUrl" to JsonPrimitive("/api/documents/19/file"),
            "formattedFileSize" to JsonPrimitive(formatted),
            "monthFolder" to JsonPrimitive(monthFolder),
        ),
    )

    /** N6 with run date 2026-11-30 and N8 with N7's window [17:29:00, 17:36:00] on 2026-11-13. */
    private fun n8() =
        GoldenNormalizer(
            runDate = LocalDate.parse("2026-11-30"),
            runStart = LocalDateTime.parse("2026-11-13T17:30:00"),
            wallNow = { LocalDateTime.parse("2026-11-13T17:35:00") },
        )

    private fun headerXml(date: String): ByteArray =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<archive version=\"6.0\">\n<header><date>$date</date><description>x</description></header></archive>"
            .toByteArray(Charsets.ISO_8859_1)

    /** A run that started at 17:30 and is checked at 17:35 on 2026-11-13: the window is [17:29:00, 17:36:00]. */
    private fun n7() =
        GoldenNormalizer(
            runStart = LocalDateTime.parse("2026-11-13T17:30:00"),
            wallNow = { LocalDateTime.parse("2026-11-13T17:35:00") },
        )

    private fun extf(stamp: String): ByteArray =
        (
            "\"EXTF\";700;21;\"Buchungsstapel\";13;$stamp;;\"EX\";\"\";\"\";12345;67890;20260101;4;20260301;20260331\r\n" +
                "Umsatz;Soll/Haben-Kennzeichen\r\n20,00;\"S\"\r\n"
        ).toByteArray(Charsets.ISO_8859_1)
}
