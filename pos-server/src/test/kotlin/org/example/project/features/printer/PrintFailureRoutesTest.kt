package org.example.project.features.printer

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.printer.PrinterDto
import org.example.project.core.domain.dto.setup.ShopHeaderData
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.Language
import org.example.project.core.error.PosErrorCode
import org.example.project.core.error.ProblemDetail
import org.example.project.features.printer.domain.service.PrinterService
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.sales.zBonFullDay
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A printer that reports failure must surface as 502 `PRINTER_UNAVAILABLE` from the Z-Bon print
 * (`POST /api/z-bon/{id}/print`) and the reference print (`POST /api/orders/reference-print`), the
 * way the bill print does, instead of a silent 200. A successful print keeps answering 200. Only
 * the printer hardware is replaced; routes, services and the database are the real ones.
 */
@Tag("testdb")
@DisplayName("Z-Bon and reference print failures reach the caller")
class PrintFailureRoutesTest {
    /** Prints nothing; answers with the configured outcome. */
    private class StubPrinter(
        private val success: Boolean,
    ) : PrinterService {
        private fun outcome() =
            PrinterDto.PrintResponseDto(
                success = success,
                message = if (success) "recorded" else "paper out",
                timestamp = "now",
            )

        override suspend fun printBill(
            bill: BillDto.BillResponseDto,
            printedBy: String,
            printerId: Long?,
            bewirtungsbeleg: Boolean,
        ) = error("not printed in this test")

        override suspend fun printOrder(
            order: OrderDto.OrderResponseDto,
            printerId: Long?,
            language: Language?,
            takeAway: Boolean,
        ) = error("not printed in this test")

        override suspend fun printZBon(
            format: suspend () -> ByteArray,
            printerId: Long?,
        ) = outcome()

        override suspend fun printReferencePrint(
            shopHeader: ShopHeaderData,
            tableNumber: String,
            employeeNumber: String,
            dateTime: String,
            items: List<OrderItemDto.OrderItemResponseDto>,
            printerId: Long?,
        ) = outcome()

        override suspend fun testPrint(
            printerLocationId: Long,
            printedBy: String,
        ) = error("not printed in this test")
    }

    private fun useStubPrinter(success: Boolean) = loadKoinModules(module { single<PrinterService> { StubPrinter(success) } })

    private suspend fun HttpClient.setPrinting(
        adminToken: String,
        enabled: Boolean,
    ) {
        val response =
            put("/api/v1/config/1/print-settings") {
                bearerAuth(adminToken)
                setBody(TextContent("""{"enabled": $enabled}""", ContentType.Application.Json))
            }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    }

    private suspend fun assertPrinterUnavailable(response: HttpResponse) {
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.BadGateway, response.status, body)
        assertEquals(PosErrorCode.PRINTER_UNAVAILABLE.name, testJson.decodeFromString<ProblemDetail>(body).code, body)
        assertTrue(body.contains("paper out"), "the printer's reason reaches the caller: $body")
    }

    private fun TestSeed.seedZBon(): Long {
        val admin = admin()
        val shop = shop()
        return zBonFullDay(shop.shopId, admin.id)
    }

    @Test
    fun `a failing printer makes the Z-Bon print answer 502 PRINTER_UNAVAILABLE`() {
        var zbonId = 0L
        testDbApp(
            setupData = { db ->
                zbonId = db.seed.seedZBon()
                useStubPrinter(success = false)
            },
        ) { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            assertPrinterUnavailable(client.post("/api/z-bon/$zbonId/print") { bearerAuth(admin) })
        }
    }

    @Test
    fun `a successful Z-Bon print still answers 200 with the printer's outcome`() {
        var zbonId = 0L
        testDbApp(
            setupData = { db ->
                zbonId = db.seed.seedZBon()
                useStubPrinter(success = true)
            },
        ) { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon/$zbonId/print") { bearerAuth(admin) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertTrue(response.bodyAsText().contains("recorded"))
        }
    }

    private fun TestSeed.seedTableWithItem(): Pair<Long, Long> {
        admin()
        shop()
        val fixture = tableWithSession("REF")
        val item = orderItemInSession(fixture.sessionId, ItemStatus.OPEN)
        return fixture.tableId to item
    }

    private suspend fun HttpClient.referencePrint(
        token: String,
        tableId: Long,
        itemId: Long,
    ): HttpResponse =
        post("/api/orders/reference-print") {
            bearerAuth(token)
            setBody(TextContent("""{"tableId": $tableId, "orderItemIds": [$itemId]}""", ContentType.Application.Json))
        }

    @Test
    fun `a failing printer makes the reference print answer 502 PRINTER_UNAVAILABLE`() {
        var ids = 0L to 0L
        testDbApp(
            setupData = { db ->
                ids = db.seed.seedTableWithItem()
                useStubPrinter(success = false)
            },
        ) { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            client.setPrinting(admin, enabled = true)
            try {
                assertPrinterUnavailable(client.referencePrint(admin, ids.first, ids.second))
            } finally {
                client.setPrinting(admin, enabled = false)
            }
        }
    }

    @Test
    fun `a successful reference print still answers 200`() {
        var ids = 0L to 0L
        testDbApp(
            setupData = { db ->
                ids = db.seed.seedTableWithItem()
                useStubPrinter(success = true)
            },
        ) { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            client.setPrinting(admin, enabled = true)
            try {
                val response = client.referencePrint(admin, ids.first, ids.second)
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            } finally {
                client.setPrinting(admin, enabled = false)
            }
        }
    }
}
