package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.auth.data.TemporarySessionStore
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.fiscal.transactionAuditRows
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.platform.setPin
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInfo
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * R5-1: a manager step-up must reach the order service's price checks, not only the route gate.
 *
 * A step-up lends `DISCOUNT_GRANT` / `PRICE_OVERRIDE`; `/me` listed them and the till unlocked its
 * discount panel, but `OrderServiceImpl` re-resolved the cashier's GROUP for the steep-discount and
 * custom-price checks. That second opinion could not see the step-up, so the server answered
 * `403 DISCOUNT_NOT_ALLOWED` / `403 CUSTOM_PRICE_NOT_ALLOWED` for exactly what the panel offered
 * (checklist case 13.7). The service now reads the set the route gate resolved.
 *
 * Each case runs the whole life of one step-up over real HTTP — refused, lent, withdrawn — on the
 * same cashier token, so the only thing that changes between the three orders is the step-up.
 */
@DisplayName("Step-up reaches the order price checks")
@Tag("testdb")
class StepUpPriceAuthorityTest {
    /** A till per test: `TemporarySessionStore` is process-wide and survives between tests. */
    private var device = "POS-STEPUP-PRICE"

    @BeforeEach
    fun freshDevice(info: TestInfo) {
        device = "POS-STEPUP-PRICE-${info.displayName.hashCode()}"
        TemporarySessionStore.getSessionByDevice(device)?.let { TemporarySessionStore.removeSession(it.sessionId) }
    }

    private fun setupTill(db: TestDbScope) {
        db.seed.manager()
        db.seed.cashier()
        db.seed.defaultVatRates()
        db.seed.setTseMode(TseMode.SIMULATION)
        db.seed.fiscalTerminal(deviceId = device, clientId = "TER-${device.hashCode()}")
    }

    private fun idOf(
        db: TestDbScope,
        username: String,
    ) = db.seed
        .employeeByUsername(username)
        .id
        .toString()

    /** One line of a product with no open price, onto [sessionId]. */
    private suspend fun HttpClient.order(
        token: String,
        sessionId: Long,
        line: String,
    ): HttpResponse =
        post("/api/orders") {
            bearerAuth(token)
            setBody(TextContent("""{"tableInfoId": $sessionId, "orderItems": [$line]}""", ContentType.Application.Json))
        }

    /** A manager enters their PIN at this till and lends [capability] to the cashier holding [token]. */
    private suspend fun HttpClient.stepUp(
        db: TestDbScope,
        token: String,
        capability: Capability,
    ): String {
        db.seed.setPin(db.seed.employeeByUsername("manager").id, "4321")
        val created =
            post("/api/auth/temporary-session") {
                bearerAuth(token)
                header("X-Device-ID", device)
                setBody(
                    TextContent(
                        """{"managerUsername":"manager","managerPin":"4321","deviceId":"$device","requestedCapability":"${capability.name}"}""",
                        ContentType.Application.Json,
                    ),
                )
            }
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        return assertNotNull(TemporarySessionStore.getSessionByDevice(device)).sessionId
    }

    /** "Sitzung beenden" — the step-up ends at once, not at expiry. */
    private suspend fun HttpClient.endStepUp(
        token: String,
        sessionId: String,
    ) {
        val ended =
            delete("/api/auth/temporary-session/$sessionId") {
                bearerAuth(token)
                header("X-Device-ID", device)
            }
        assertEquals(HttpStatusCode.NoContent, ended.status, ended.bodyAsText())
    }

    private fun assertRefused(
        response: HttpResponse,
        code: String,
        body: String,
    ) {
        assertEquals(HttpStatusCode.Forbidden, response.status, body)
        assertTrue(code in body, "expected $code, got: $body")
    }

    /** The ids of the orders booked on [sessionId]. */
    private fun ordersOn(
        db: TestDbScope,
        sessionId: Long,
    ): List<Long> =
        db.sql.longs(
            "SELECT DISTINCT orders_id FROM t_order_item WHERE table_session_id = ? AND orders_id IS NOT NULL ORDER BY orders_id",
            sessionId,
        )

    /** The CREATE_ORDER audit row written for [orderId]. */
    private fun auditRowFor(
        db: TestDbScope,
        orderId: Long,
    ) = db.transactionAuditRows().single { it.operation == "CREATE_ORDER" && it.entityId == orderId.toString() }

    @Test
    fun `a lent DISCOUNT_GRANT lets the server accept 25 percent, and only while the step-up lasts`() =
        testDbApp(setupData = { db -> setupTill(db) }) { client, db ->
            val cashier = TestAuthHelper.loginAs(client, "cashier", deviceId = device)
            val category = db.seed.category(name = "SUD_Cat")
            val product = db.seed.createProduct(categoryId = category.id, productName = "SUD_Prod", productNumber = "SUD_P")
            val tws = db.seed.tableWithSession(tableNumber = "SUD_T1")
            val sessionId = tws.sessionId
            // 25 % off: the multiplier 0.75 is below the 0.80 a cashier may grant unaided.
            val line = """{"productId": ${product.id}, "unitPrice": "9.99", "quantity": 1, "discount": 0.75}"""

            val before = client.order(cashier, sessionId, line)
            assertRefused(before, "DISCOUNT_NOT_ALLOWED", before.bodyAsText())
            assertTrue(ordersOn(db, sessionId).isEmpty(), "a refused order must book nothing")

            val stepUp = client.stepUp(db, cashier, Capability.DISCOUNT_GRANT)
            val during = client.order(cashier, sessionId, line)
            assertEquals(
                HttpStatusCode.Created,
                during.status,
                "the step-up lends DISCOUNT_GRANT, so the server must accept what the panel offers: ${during.bodyAsText()}",
            )
            val orderId = ordersOn(db, sessionId).single()

            // The actor stays the cashier; the manager whose PIN lent the authority is the second name.
            val row = auditRowFor(db, orderId)
            assertEquals(idOf(db, "cashier"), row.employeeId)
            assertEquals("TEMPORARY_SESSION", row.authorizationType)
            assertEquals(idOf(db, "manager"), row.authorizingManagerId)

            client.endStepUp(cashier, stepUp)
            val after = client.order(cashier, sessionId, line)
            assertRefused(after, "DISCOUNT_NOT_ALLOWED", after.bodyAsText())
            assertEquals(listOf(orderId), ordersOn(db, sessionId), "the withdrawn step-up must book nothing more")
        }

    @Test
    fun `a lent PRICE_OVERRIDE lets the server accept a custom price, and only while the step-up lasts`() =
        testDbApp(setupData = { db -> setupTill(db) }) { client, db ->
            val cashier = TestAuthHelper.loginAs(client, "cashier", deviceId = device)
            val category = db.seed.category(name = "SUP_Cat")
            // A product with no open price: a custom price on it needs PRICE_OVERRIDE.
            val product = db.seed.createProduct(categoryId = category.id, productName = "SUP_Prod", productNumber = "SUP_P")
            val tws = db.seed.tableWithSession(tableNumber = "SUP_T1")
            val sessionId = tws.sessionId
            val line = """{"productId": ${product.id}, "unitPrice": "5.00", "quantity": 1, "customPrice": true}"""

            val before = client.order(cashier, sessionId, line)
            assertRefused(before, "CUSTOM_PRICE_NOT_ALLOWED", before.bodyAsText())

            val stepUp = client.stepUp(db, cashier, Capability.PRICE_OVERRIDE)
            val during = client.order(cashier, sessionId, line)
            assertEquals(HttpStatusCode.Created, during.status, during.bodyAsText())
            val booked =
                db.sql.rows("SELECT unit_price FROM t_order_item WHERE table_session_id = ?", sessionId).single()["unit_price"] as BigDecimal
            assertEquals(0, BigDecimal("5.00").compareTo(booked), "the line is booked at the custom price, got $booked")

            client.endStepUp(cashier, stepUp)
            val after = client.order(cashier, sessionId, line)
            assertRefused(after, "CUSTOM_PRICE_NOT_ALLOWED", after.bodyAsText())
        }

    @Test
    fun `a step-up lends exactly what was asked for, so PRICE_OVERRIDE does not unlock a steep discount`() =
        testDbApp(setupData = { db -> setupTill(db) }) { client, db ->
            val cashier = TestAuthHelper.loginAs(client, "cashier", deviceId = device)
            val category = db.seed.category(name = "SUS_Cat")
            val product = db.seed.createProduct(categoryId = category.id, productName = "SUS_Prod", productNumber = "SUS_P")
            val tws = db.seed.tableWithSession(tableNumber = "SUS_T1")

            // T5-5 on the server side: the two authorities stay separate even when lent.
            client.stepUp(db, cashier, Capability.PRICE_OVERRIDE)
            val response =
                client.order(
                    cashier,
                    tws.sessionId,
                    """{"productId": ${product.id}, "unitPrice": "9.99", "quantity": 1, "discount": 0.75}""",
                )
            assertRefused(response, "DISCOUNT_NOT_ALLOWED", response.bodyAsText())
        }

    @Test
    fun `a step-up granted to one cashier does not unlock a steep discount for a colleague at the same till`() =
        testDbApp(
            setupData = { db ->
                setupTill(db)
                db.seed.cashier(employeeNumber = "CSH004", username = "colleague")
            },
        ) { client, db ->
            val cashier = TestAuthHelper.loginAs(client, "cashier", deviceId = device)
            val colleague = TestAuthHelper.loginAs(client, "colleague", deviceId = device)
            val category = db.seed.category(name = "SUC_Cat")
            val product = db.seed.createProduct(categoryId = category.id, productName = "SUC_Prod", productNumber = "SUC_P")
            val tws = db.seed.tableWithSession(tableNumber = "SUC_T1")

            client.stepUp(db, cashier, Capability.DISCOUNT_GRANT)
            val response =
                client.order(
                    colleague,
                    tws.sessionId,
                    """{"productId": ${product.id}, "unitPrice": "9.99", "quantity": 1, "discount": 0.75}""",
                )
            assertRefused(response, "DISCOUNT_NOT_ALLOWED", response.bodyAsText())
        }
}
