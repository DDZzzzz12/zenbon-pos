package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.example.project.core.domain.dto.terminal.TerminalDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.websocket.PendingBillingRequestStore
import org.example.project.features.auth.data.TemporarySessionStore
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.terminal.data.service.PairAttemptLimiter
import org.example.project.features.tse.domain.session.TseAdminSession
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.fiscal.billRow
import org.example.project.testutils.seed.fiscal.paymentRow
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.platform.terminalDeviceEmployee
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.sessionOwner
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.example.project.utils.formatter.currentInstant
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Finding OS-b, as the owner decided it (2026-09-28): what matters is WHO a bill is registered under,
 * not which device sends it. A bill registered under the shared station account — what a station JWT
 * and a bare station device token act as — is refused in every form; a bill registered under a real
 * person is allowed, even when that person's own login is sent from the station device.
 *
 * Every billing endpoint is called as the station account by every way it can speak — its station
 * JWT, its bare `X-Device-Token`, and its station JWT under a manager step-up lending the lendable
 * bill overrides — and must be refused without writing anything. The step-up lends capabilities; it
 * does not change attribution: the request still carries the station account's employee id, so the
 * bill would still be registered under the station account. The capability mask alone could not
 * refuse it, because a step-up is applied after the mask and lends `BILL_VOID` / `BILL_CHANGE_PAYMENT`.
 *
 * A manager's OWN login on the station device is the other side of the rule: the bill is registered
 * under the manager (`bill.employee`, DSFinV-K BEDIENER) and signed under the station's terminal.
 * The till is unchanged.
 *
 * Every station leg runs under the shipped credentials: pairing over real HTTP, then either the
 * station JWT from `POST /api/v1/terminals/session` or the bare device token.
 */
@DisplayName("Billing is refused under the station account, allowed under a person's own login")
@Tag("testdb")
class StationBillingRouteTest {
    private val stationDevice = "station-billing-device"
    private val tillDevice = "till-billing-device"
    private val stepUpSessionId = "SESSION-station-billing"

    @BeforeEach
    fun resetState() {
        PairAttemptLimiter.resetAllForTests()
        TseAdminSession.clear()
        PendingBillingRequestStore.reset()
    }

    @AfterEach
    fun cleanUp() {
        TemporarySessionStore.removeSession(stepUpSessionId)
        PendingBillingRequestStore.reset()
        // deleteBill leaves a reverse-bill number reservation behind; a fresh DB would re-derive it.
        BillNumberTracker.clearAll()
    }

    /** Ids created by [setup], readable inside the test body. */
    private data class Fixture(
        val tableId: Long,
        val sessionId: Long,
        val ownerUsername: String,
        val itemIds: List<Long>,
        val settledBillId: Long,
        val cashTypeId: Long,
    )

    private var fixture: Fixture? = null

    private fun setup(db: TestDbScope) {
        db.seed.admin()
        db.seed.manager()
        db.seed.terminalDeviceEmployee()
        db.seed.shop()
        val vat = db.seed.defaultVatRates().first()
        db.seed.setTseMode(TseMode.SIMULATION)
        db.seed.fiscalTerminal(deviceId = tillDevice, clientId = "TER-TILL-OSB")
        val cash = db.seed.paymentType("Cash", isCash = true)
        val category = db.seed.category(name = "OSB_Cat")
        val product = db.seed.createProduct(categoryId = category.id, productName = "OSB_Prod", productNumber = "OSB_P")
        // Owner is the cashier `tbl_OSB1`, which TestData creates for the session.
        val tws = db.seed.tableWithSession(tableNumber = "OSB1")

        val owner = db.seed.employeeByUsername("tbl_OSB1").id
        val items = listOf("10.00", "5.50").map { price -> db.seed.orderLine(tws.sessionId, product.id, vat, unitPrice = price) }
        // An already settled bill on the same session — the target of the Storno legs.
        val now = currentTimeStamp()
        val settled = db.seed.billRow(owner, tws.sessionId, "OSB-1", billAmount = "30.00", startTime = now)
        db.seed.paymentRow(settled, cash.id, "30.00", now)
        fixture =
            Fixture(
                tableId = tws.tableId,
                sessionId = tws.sessionId,
                ownerUsername = "tbl_OSB1",
                itemIds = items,
                settledBillId = settled,
                cashTypeId = cash.id,
            )
    }

    // --- station credentials ----------------------------------------------------------------

    /** Pairs an ORDER_STATION to [stationDevice]; returns its device token. */
    private suspend fun pairStation(client: HttpClient): String {
        val admin = TestAuthHelper.loginAsAdmin(client)
        val created =
            client
                .post("/api/v1/terminals") {
                    bearerAuth(admin)
                    setBody(TextContent("""{"name":"Station","role":"ORDER_STATION"}""", ContentType.Application.Json))
                }.let { testJson.decodeFromString<TerminalDto.TerminalResponseDto>(it.bodyAsText()) }
        val code =
            client
                .post("/api/v1/terminals/${created.id}/pairing-code") { bearerAuth(admin) }
                .let { testJson.decodeFromString<TerminalDto.PairingCodeResponseDto>(it.bodyAsText()) }
                .code
        return client
            .post("/api/v1/terminals/pair") {
                setBody(TextContent("""{"code":"$code","deviceId":"$stationDevice"}""", ContentType.Application.Json))
            }.let { testJson.decodeFromString<TerminalDto.PairDeviceResponseDto>(it.bodyAsText()) }
            .deviceToken
    }

    private suspend fun stationJwt(
        client: HttpClient,
        deviceToken: String,
    ): String {
        val session = client.post("/api/v1/terminals/session") { header("X-Device-Token", deviceToken) }
        assertEquals(HttpStatusCode.OK, session.status, session.bodyAsText())
        return testJson.decodeFromString<TerminalDto.StationSessionResponseDto>(session.bodyAsText()).accessToken
    }

    /** A manager step-up at the station, lent to the station account, lending the bill overrides. */
    private fun stepUpAtStation(db: TestDbScope) {
        val managerId =
            db.seed
                .employeeByUsername("manager")
                .id
                .toString()
        TemporarySessionStore.addSession(
            TemporarySessionStore.SessionInfo(
                sessionId = stepUpSessionId,
                managerId = managerId,
                managerName = "Test Manager",
                managerRole = EmployeeRole.MANAGER,
                deviceId = stationDevice,
                requestingEmployeeId =
                    db.seed
                        .terminalDeviceEmployee()
                        .id
                        .toString(),
                grantedCapabilities =
                    setOf(Capability.BILL_VOID, Capability.BILL_CHANGE_PAYMENT, Capability.TABLE_SESSION_OVERRIDE),
                createdAt = currentInstant(),
                expiresAt = currentInstant().plus(5.minutes),
            ),
        )
    }

    /**
     * One way of speaking as the station account. [stepUp] runs the call under an active manager
     * step-up lent to that account on the station device.
     */
    private data class StationPrincipal(
        val name: String,
        val stepUp: Boolean = false,
        val auth: HttpRequestBuilder.() -> Unit,
    )

    /** Station JWT, bare device token, and the station JWT under a manager step-up. */
    private suspend fun stationAccountPrincipals(client: HttpClient): List<StationPrincipal> {
        val deviceToken = pairStation(client)
        val jwt = stationJwt(client, deviceToken)
        return listOf(
            StationPrincipal("station JWT") { bearerAuth(jwt) },
            StationPrincipal("station device token") { header("X-Device-Token", deviceToken) },
            StationPrincipal("station JWT under a manager step-up", stepUp = true) { bearerAuth(jwt) },
        )
    }

    /** Runs [block] as [principal], with its step-up active for exactly that call. */
    private suspend fun <T> asStation(
        db: TestDbScope,
        principal: StationPrincipal,
        block: suspend () -> T,
    ): T {
        if (principal.stepUp) stepUpAtStation(db)
        try {
            return block()
        } finally {
            TemporarySessionStore.removeSession(stepUpSessionId)
        }
    }

    /** Pairs the station, then returns the manager's OWN login sent from the station device. */
    private suspend fun managerAtStation(client: HttpClient): HttpRequestBuilder.() -> Unit {
        pairStation(client)
        val manager = TestAuthHelper.loginAs(client, "manager", deviceId = stationDevice)
        return {
            bearerAuth(manager)
            header("X-Device-ID", stationDevice)
        }
    }

    // --- the billing endpoints ----------------------------------------------------------------

    /** A PARTIAL bill: only the first of the two open lines. */
    private fun partialBillJson(f: Fixture) =
        """{"tableSessionId":${f.sessionId},"orderItems":[${f.itemIds.first()}],"billAmount":"10.00",""" +
            """"payments":[{"amount":"10.00","paymentTypeId":${f.cashTypeId}}]}"""

    private suspend fun HttpClient.createBill(
        f: Fixture,
        auth: HttpRequestBuilder.() -> Unit,
    ): HttpResponse =
        post("/api/v1/bills") {
            auth()
            setBody(TextContent(partialBillJson(f), ContentType.Application.Json))
        }

    private suspend fun HttpClient.createBillWithCard(
        f: Fixture,
        auth: HttpRequestBuilder.() -> Unit,
    ): HttpResponse =
        get("/api/bills/create-with-card") {
            auth()
            parameter("cardTerminalId", 1)
            parameter("amountCents", 1000)
            parameter("request", partialBillJson(f))
        }

    private suspend fun HttpClient.voidBill(
        f: Fixture,
        auth: HttpRequestBuilder.() -> Unit,
    ): HttpResponse = delete("/api/v1/bills/${f.settledBillId}?reason=test") { auth() }

    private suspend fun HttpClient.requestBilling(
        f: Fixture,
        auth: HttpRequestBuilder.() -> Unit,
    ): HttpResponse = post("/api/tables/${f.tableId}/request-billing") { auth() }

    // --- state probes -------------------------------------------------------------------------

    private fun billCount(db: TestDbScope): Long = db.sql.long("SELECT count(*) FROM bill")

    private fun itemsStillOpen(
        db: TestDbScope,
        f: Fixture,
    ): Boolean = f.itemIds.all { db.sql.string("SELECT item_status FROM t_order_item WHERE id = ?", it) == ItemStatus.OPEN.name }

    private fun settledBillUntouched(
        db: TestDbScope,
        f: Fixture,
    ): Boolean = db.sql.rows("SELECT deleting_reason FROM bill WHERE id = ?", f.settledBillId).single()["deleting_reason"] == null

    private fun assertForbidden(
        response: HttpResponse,
        who: String,
    ) {
        assertEquals(HttpStatusCode.Forbidden, response.status, "$who must be refused with 403")
    }

    // --- station legs ------------------------------------------------------------------------

    @Test
    fun `no bill, whole or partial, is created under the station account`() =
        testDbApp(setupData = { db -> setup(db) }) { client, db ->
            val f = fixture!!
            val before = billCount(db)
            for (p in stationAccountPrincipals(client)) {
                assertForbidden(asStation(db, p) { client.createBill(f, p.auth) }, p.name)
            }
            assertEquals(before, billCount(db), "a refused bill writes nothing")
            assertTrue(itemsStillOpen(db, f), "a refused bill pays no line")
        }

    @Test
    fun `no card-payment bill is started under the station account`() =
        testDbApp(setupData = { db -> setup(db) }) { client, db ->
            val f = fixture!!
            val before = billCount(db)
            for (p in stationAccountPrincipals(client)) {
                assertForbidden(asStation(db, p) { client.createBillWithCard(f, p.auth) }, p.name)
            }
            assertEquals(before, billCount(db))
            assertTrue(itemsStillOpen(db, f))
        }

    @Test
    fun `no Storno under the station account, not even under a step-up lending BILL_VOID`() =
        testDbApp(setupData = { db -> setup(db) }) { client, db ->
            val f = fixture!!
            for (p in stationAccountPrincipals(client)) {
                assertForbidden(asStation(db, p) { client.voidBill(f, p.auth) }, p.name)
            }
            assertTrue(settledBillUntouched(db, f), "a refused Storno reverses nothing")
        }

    /**
     * The one endpoint outside `BILL_*`: `request-billing` is `TABLE_WRITE`, which the station mask
     * holds, so only the attribution rule refuses it. The bare device token never reaches the handler
     * — the route is JWT-only, so it is refused at authentication (401), not by the billing rule.
     */
    @Test
    fun `the station account may not ask for the bill either`() =
        testDbApp(setupData = { db -> setup(db) }) { client, db ->
            val f = fixture!!
            val owner = db.seed.sessionOwner(f.sessionId).toString()
            for (p in stationAccountPrincipals(client)) {
                val response = asStation(db, p) { client.requestBilling(f, p.auth) }
                if (p.name == "station device token") {
                    assertTrue(
                        response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden,
                        "${p.name} must be refused, was ${response.status}",
                    )
                } else {
                    assertForbidden(response, p.name)
                }
            }
            assertTrue(PendingBillingRequestStore.getForEmployee(owner).isEmpty(), "a refused request reaches nobody")
        }

    // --- a person's own login on the station device bills, attributed to that person ------------

    private fun terminalDeviceOf(
        db: TestDbScope,
        billId: Long,
    ): String? = db.sql.strings("SELECT t.device_id FROM bill b LEFT JOIN terminals t ON t.id = b.terminal_id WHERE b.id = ?", billId).single()

    private fun employeeUsernameOf(
        db: TestDbScope,
        billId: Long,
    ): String = db.sql.string("SELECT e.username FROM bill b JOIN employees e ON e.employee_id = b.employee_id WHERE b.id = ?", billId)!!

    private fun billIds(db: TestDbScope): Set<Long> = db.sql.longs("SELECT id FROM bill").toSet()

    /** The single bill written since [before] was taken. */
    private fun newBill(
        db: TestDbScope,
        before: Set<Long>,
    ): Long = (billIds(db) - before).single()

    /**
     * Written under [employee] (`bill.employee`, DSFinV-K BEDIENER) and signed under the station's
     * terminal.
     */
    private fun assertBillAtStation(
        db: TestDbScope,
        billId: Long,
        employee: String,
        what: String,
    ) {
        assertEquals(employee, employeeUsernameOf(db, billId), "the $what is registered under $employee")
        assertEquals(stationDevice, terminalDeviceOf(db, billId), "the $what is signed under the station's terminal")
    }

    /**
     * A Storno carries over the employee of the bill it reverses
     * (`BillServiceImpl`: `employeeId = bill.employeeId`) — here the table's cashier — so for it
     * the rule reads the ACTING employee, the one the request and its audit row are attributed to.
     */
    @Test
    fun `a manager's own login on the station device bills and voids, attributed to the manager`() =
        testDbApp(setupData = { db -> setup(db) }) { client, db ->
            val f = fixture!!
            val manager = managerAtStation(client)

            val beforeCreate = billIds(db)
            val created = client.createBill(f, manager)
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            assertBillAtStation(db, newBill(db, beforeCreate), "manager", "bill")

            val beforeVoid = billIds(db)
            val voided = client.voidBill(f, manager)
            assertEquals(HttpStatusCode.OK, voided.status, voided.bodyAsText())
            assertBillAtStation(db, newBill(db, beforeVoid), f.ownerUsername, "Storno")
        }

    @Test
    fun `a manager's own login on the station device may ask for the bill`() =
        testDbApp(setupData = { db -> setup(db) }) { client, db ->
            val f = fixture!!
            val owner = db.seed.sessionOwner(f.sessionId).toString()
            val response = client.requestBilling(f, managerAtStation(client))
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertTrue(PendingBillingRequestStore.getForEmployee(owner).isNotEmpty(), "the owner is asked")
        }

    @Test
    fun `a manager's own login on the station device is not refused the card-payment flow`() =
        testDbApp(setupData = { db -> setup(db) }) { client, db ->
            val f = fixture!!
            val response = client.createBillWithCard(f, managerAtStation(client))
            assertNotEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
        }

    // --- the till is unchanged -----------------------------------------------------------------

    @Test
    fun `the till still bills, voids and asks for the bill`() =
        testDbApp(setupData = { db -> setup(db) }) { client, db ->
            val f = fixture!!
            db.seed.cashier(employeeNumber = "W_OSB", username = "waiter_osb")
            val owner = TestAuthHelper.loginAs(client, f.ownerUsername, deviceId = tillDevice)
            val waiter = TestAuthHelper.loginAs(client, "waiter_osb", deviceId = tillDevice)
            val manager = TestAuthHelper.loginAs(client, "manager", deviceId = tillDevice)

            val requested = client.requestBilling(f) { bearerAuth(waiter) }
            assertEquals(HttpStatusCode.OK, requested.status, requested.bodyAsText())

            val created = client.createBill(f) { bearerAuth(owner) }
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())

            val voided = client.voidBill(f) { bearerAuth(manager) }
            assertEquals(HttpStatusCode.OK, voided.status, voided.bodyAsText())
        }

    @Test
    fun `the till's card-payment flow is not refused by the station rule`() =
        testDbApp(setupData = { db -> setup(db) }) { client, db ->
            val f = fixture!!
            val owner = TestAuthHelper.loginAs(client, f.ownerUsername, deviceId = tillDevice)
            val response = client.createBillWithCard(f) { bearerAuth(owner) }
            assertNotEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
        }
}
