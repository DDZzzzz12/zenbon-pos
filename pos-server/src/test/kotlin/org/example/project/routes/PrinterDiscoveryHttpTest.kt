package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.core.domain.enums.setup.IppDocumentFormat
import org.example.project.core.error.PosErrorCode
import org.example.project.infrastructure.errors.PosException
import org.example.project.printer.ipp.domain.model.DiscoveredPrinter
import org.example.project.printer.ipp.domain.service.IppPrinterService
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.loginAsAuditor
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.dsl.module
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * HTTP contract of `GET /api/printer-discovery/discover`, `POST /api/printer-discovery/print-pdf` and
 * `POST /api/printer-discovery/test-print/{printerLocationId}`. The IPP client is replaced by [StubIpp], so nothing
 * scans the LAN, talks to CUPS or reaches a printer; routes, services and the database are the real ones.
 */
@Tag("testdb")
class PrinterDiscoveryHttpTest {
    private class StubIpp : IppPrinterService {
        class Sent(
            val uri: String,
            val bytes: Int,
            val format: IppDocumentFormat?,
        )

        val sent = mutableListOf<Sent>()
        var discoverFailure: PosException? = null
        var printFailure: PosException? = null

        override suspend fun discoverPrinters(): List<DiscoveredPrinter> {
            discoverFailure?.let { throw it }
            return listOf(
                DiscoveredPrinter(
                    name = "Kitchen IPP",
                    uri = "ipp://10.0.0.5/ipp/print",
                    makeAndModel = "Acme P1",
                    state = "idle",
                    supportedFormats = listOf("application/pdf"),
                ),
                DiscoveredPrinter(name = "Bar IPP", uri = "ipp://10.0.0.6/ipp/print", state = "stopped"),
            )
        }

        override suspend fun getPrinterStatus(printerUri: String): DiscoveredPrinter = error("not used")

        override suspend fun printViaIpp(
            data: ByteArray,
            printerUri: String,
        ): String = printViaIpp(data, printerUri, IppDocumentFormat.ESC_POS)

        override suspend fun printViaIpp(
            data: ByteArray,
            printerUri: String,
            documentFormat: IppDocumentFormat,
        ): String {
            printFailure?.let { throw it }
            sent += Sent(printerUri, data.size, documentFormat)
            return "stub printed ${data.size}"
        }

        override suspend fun getSupportedFormats(printerUri: String): List<String> = error("not used")
    }

    private val ipp = StubIpp()

    private fun app(block: suspend ApplicationTestBuilder.(HttpClient, TestDbScope) -> Unit) =
        testDbApp(
            setupData = { it.seed.admin() },
            overrides = listOf(module { single<IppPrinterService> { ipp } }),
            block = block,
        )

    private suspend fun HttpClient.createLocation(
        token: String,
        name: String,
        setup: String,
    ): Long {
        val response =
            post("/api/printer-location") {
                bearerAuth(token)
                setBody(
                    TextContent(
                        """{"printerLocation":"$name","printBill":false,"printerSetup":$setup}""",
                        ContentType.Application.Json,
                    ),
                )
            }
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return Json
            .parseToJsonElement(response.bodyAsText())
            .jsonObject
            .getValue("id")
            .jsonPrimitive.long
    }

    private fun ippSetup(format: String) =
        """{"printerType":"IPP","printerName":"IPP $format","printerIp":"ipp://stub/ipp/print","ippDocumentFormat":"$format"}"""

    private suspend fun HttpClient.printPdf(
        token: String,
        locationId: String?,
        file: ByteArray?,
    ): HttpResponse =
        submitFormWithBinaryData(
            url = "/api/printer-discovery/print-pdf",
            formData =
                formData {
                    if (locationId != null) append("printerLocationId", locationId)
                    if (file != null) {
                        append(
                            "file",
                            file,
                            Headers.build {
                                append(HttpHeaders.ContentType, "application/pdf")
                                append(HttpHeaders.ContentDisposition, "filename=\"doc.pdf\"")
                            },
                        )
                    }
                },
        ) { bearerAuth(token) }

    @Test
    fun `discover lists what the IPP client found and relays its 503`() =
        app { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val ok = client.get("/api/printer-discovery/discover") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())
            val printers = Json.parseToJsonElement(ok.bodyAsText()).jsonArray.map { it.jsonObject }
            assertEquals(listOf("Kitchen IPP", "Bar IPP"), printers.map { it.getValue("name").jsonPrimitive.content })
            assertEquals("ipp://10.0.0.5/ipp/print", printers[0].getValue("uri").jsonPrimitive.content)
            assertEquals("Acme P1", printers[0].getValue("makeAndModel").jsonPrimitive.content)
            assertEquals(
                "application/pdf",
                printers[0]
                    .getValue("supportedFormats")
                    .jsonArray
                    .single()
                    .jsonPrimitive.content,
            )
            assertEquals("stopped", printers[1].getValue("state").jsonPrimitive.content)

            ipp.discoverFailure = PosException(PosErrorCode.PRINTER_UNAVAILABLE, HttpStatusCode.ServiceUnavailable, "CUPS is down")
            val down = client.get("/api/printer-discovery/discover") { bearerAuth(token) }
            assertEquals(HttpStatusCode.ServiceUnavailable, down.status, down.bodyAsText())
        }

    @Test
    fun `print-pdf sends the file to a PDF-capable IPP location`() =
        app { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val location = client.createLocation(token, "Office", ippSetup("PDF"))

            val response = client.printPdf(token, location.toString(), "%PDF-1.4 test".toByteArray())

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertTrue(body.getValue("success").jsonPrimitive.boolean)
            assertEquals("stub printed 13", body.getValue("message").jsonPrimitive.content)
            val sent = ipp.sent.single()
            assertEquals("ipp://stub/ipp/print", sent.uri)
            assertEquals(13, sent.bytes)
            assertEquals(IppDocumentFormat.PDF, sent.format)
        }

    @Test
    fun `print-pdf refuses a missing field, an empty file, an unknown location and a location that cannot take a PDF`() =
        app { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val escPos = client.createLocation(token, "Receipt", ippSetup("ESC_POS"))
            val usb = client.createLocation(token, "Usb", """{"printerType":"USB","printerName":"USB 1"}""")
            val pdf = "%PDF".toByteArray()

            assertEquals(HttpStatusCode.BadRequest, client.printPdf(token, null, pdf).status)
            assertEquals(HttpStatusCode.BadRequest, client.printPdf(token, "abc", pdf).status)
            assertEquals(HttpStatusCode.BadRequest, client.printPdf(token, escPos.toString(), null).status)
            assertEquals(HttpStatusCode.BadRequest, client.printPdf(token, escPos.toString(), ByteArray(0)).status)
            assertEquals(HttpStatusCode.NotFound, client.printPdf(token, "999999", pdf).status)
            val notPdf = client.printPdf(token, escPos.toString(), pdf)
            assertEquals(HttpStatusCode.BadRequest, notPdf.status, notPdf.bodyAsText())
            assertTrue(notPdf.bodyAsText().contains("PDF"), notPdf.bodyAsText())
            val notIpp = client.printPdf(token, usb.toString(), pdf)
            assertEquals(HttpStatusCode.BadRequest, notIpp.status, notIpp.bodyAsText())
            assertTrue(notIpp.bodyAsText().contains("not an IPP printer"), notIpp.bodyAsText())
            assertTrue(ipp.sent.isEmpty(), "every refusal comes before anything is sent")
        }

    @Test
    fun `test-print sends a test page in the location's format and records the job`() =
        app { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val pdfLocation = client.createLocation(token, "Office", ippSetup("PDF"))
            val escLocation = client.createLocation(token, "Receipt", ippSetup("ESC_POS"))

            val pdf = client.post("/api/printer-discovery/test-print/$pdfLocation") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, pdf.status, pdf.bodyAsText())
            val pdfBody = Json.parseToJsonElement(pdf.bodyAsText()).jsonObject
            assertTrue(pdfBody.getValue("success").jsonPrimitive.boolean)
            assertTrue(pdfBody.getValue("printJobId").jsonPrimitive.long > 0)

            val esc = client.post("/api/printer-discovery/test-print/$escLocation") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, esc.status, esc.bodyAsText())

            assertEquals(listOf(IppDocumentFormat.PDF, IppDocumentFormat.ESC_POS), ipp.sent.map { it.format })
            assertTrue(ipp.sent.all { it.bytes > 0 })
            val history = client.get("/api/print-job-history?startDate=2000-01-01T00:00:00&endDate=2100-01-01T00:00:00") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, history.status)
            assertEquals(2, Regex("TEST_PRINT").findAll(history.bodyAsText()).count(), history.bodyAsText())
        }

    @Test
    fun `test-print refuses a malformed id and an unknown location, and reports a failing printer in the body`() =
        app { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val location = client.createLocation(token, "Office", ippSetup("ESC_POS"))

            assertEquals(HttpStatusCode.BadRequest, client.post("/api/printer-discovery/test-print/abc") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.NotFound, client.post("/api/printer-discovery/test-print/999999") { bearerAuth(token) }.status)

            ipp.printFailure = PosException(PosErrorCode.PRINTER_UNAVAILABLE, HttpStatusCode.ServiceUnavailable, "paper out")
            val failed = client.post("/api/printer-discovery/test-print/$location") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, failed.status, failed.bodyAsText())
            val body = Json.parseToJsonElement(failed.bodyAsText()).jsonObject
            assertEquals(false, body.getValue("success").jsonPrimitive.boolean)
            assertEquals("paper out", body.getValue("message").jsonPrimitive.content)
        }

    @Test
    fun `the three routes need a token and the printer capability`() =
        app { client, db ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val location = client.createLocation(admin, "Office", ippSetup("PDF"))
            val auditor = client.loginAsAuditor(db, admin)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/printer-discovery/discover").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/printer-discovery/test-print/$location").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/printer-discovery/print-pdf").status)

            assertEquals(HttpStatusCode.Forbidden, client.get("/api/printer-discovery/discover") { bearerAuth(auditor) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.post("/api/printer-discovery/test-print/$location") { bearerAuth(auditor) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.printPdf(auditor, location.toString(), "%PDF".toByteArray()).status)
            assertTrue(ipp.sent.isEmpty())
        }
}
