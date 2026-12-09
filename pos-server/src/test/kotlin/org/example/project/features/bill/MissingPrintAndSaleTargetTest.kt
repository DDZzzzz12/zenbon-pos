package org.example.project.features.bill

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.error.PosErrorCode
import org.example.project.core.error.ProblemDetail
import org.example.project.features.voucher.domain.service.VoucherService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A bill print of an unknown bill, and a voucher sale by an unknown employee, answer **500 `INTERNAL_ERROR`**.
 *
 * Both used to throw Exposed's `EntityNotFoundException`, which no StatusPages handler maps, so it fell through to
 * the `Throwable` handler. Step 5 S1 replaced it with a `PosException` carrying the same status, code and detail; these
 * tests pin that the replacement changed nothing the client sees.
 */
@Tag("testdb")
@DisplayName("A missing print or sale target keeps answering 500 INTERNAL_ERROR")
class MissingPrintAndSaleTargetTest {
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

    @Test
    fun `printing an unknown bill answers 500 INTERNAL_ERROR`() {
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
            },
        ) { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            client.setPrinting(admin, enabled = true)
            try {
                val response = client.post("/api/v1/bills/987654/print") { bearerAuth(admin) }
                val body = response.bodyAsText()
                assertEquals(HttpStatusCode.InternalServerError, response.status, body)
                val problem = testJson.decodeFromString<ProblemDetail>(body)
                assertEquals(PosErrorCode.INTERNAL_ERROR.name, problem.code, body)
                assertEquals("See server logs with traceId.", problem.detail, "the detail the Throwable handler sent")
            } finally {
                client.setPrinting(admin, enabled = false)
            }
        }
    }

    @Test
    fun `a voucher sale by an unknown employee fails with INTERNAL_ERROR and 500`() {
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
            },
        ) { _, _ ->
            val service = GlobalContext.get().get<VoucherService>()
            val failure =
                assertFailsWith<PosException> {
                    service.createVoucher(
                        employeeId = UUID.randomUUID().toString(),
                        deviceId = "test-device",
                        request = VoucherDto.CreateVoucherRequestDto(originalValue = "50.00", paymentTypeId = 1L),
                        actorCapabilities = emptySet(),
                    )
                }
            assertEquals(PosErrorCode.INTERNAL_ERROR, failure.code)
            assertEquals(HttpStatusCode.InternalServerError, failure.httpStatus)
            assertEquals("See server logs with traceId.", failure.message, "the detail the Throwable handler sent")
        }
    }
}
