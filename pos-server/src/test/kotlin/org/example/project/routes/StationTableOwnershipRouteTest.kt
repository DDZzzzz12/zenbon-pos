package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.table.TableSessionDto
import org.example.project.core.domain.dto.terminal.TerminalDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.error.PosErrorCode
import org.example.project.core.error.ProblemDetail
import org.example.project.core.websocket.PendingBillingRequestStore
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.terminal.data.service.PairAttemptLimiter
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.features.tse.domain.session.TseAdminSession
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.platform.joinRotationPool
import org.example.project.testutils.seed.platform.terminalDeviceEmployee
import org.example.project.testutils.seed.platform.withRoundRobinAssignment
import org.example.project.testutils.seed.routes.setTrainingMode
import org.example.project.testutils.seed.sales.tableWithSessionAt
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An order station never owns a table session (spec 2026-09-14). Every leg runs under a real station
 * JWT — paired over HTTP and exchanged at `POST /api/v1/terminals/session`. The guard keys on the acting
 * employee's role, and on the station path that employee is `terminal-device`.
 *
 * Every leg that changes the round-robin flag runs inside `withRoundRobinAssignment`, which
 * resets it in a `finally`: the flag lives in `ShopConfigurationManager`'s process-wide cache and would
 * otherwise leak into whichever test class runs next.
 */
@DisplayName("Order station table-session ownership")
@Tag("testdb")
class StationTableOwnershipRouteTest {
    @BeforeEach
    fun resetState() {
        PairAttemptLimiter.resetAllForTests()
        TseAdminSession.clear()
        PendingBillingRequestStore.reset()
    }

    /** Pairs an ORDER_STATION to [deviceId] and exchanges its device token for a station JWT. */
    private suspend fun stationToken(
        client: HttpClient,
        deviceId: String,
    ): String {
        val admin = TestAuthHelper.loginAsAdmin(client)
        val created =
            client
                .post("/api/v1/terminals") {
                    bearerAuth(admin)
                    setBody(TextContent("""{"name":"Station $deviceId","role":"ORDER_STATION"}""", ContentType.Application.Json))
                }.let { testJson.decodeFromString<TerminalDto.TerminalResponseDto>(it.bodyAsText()) }
        val code =
            client
                .post("/api/v1/terminals/${created.id}/pairing-code") { bearerAuth(admin) }
                .let { testJson.decodeFromString<TerminalDto.PairingCodeResponseDto>(it.bodyAsText()) }
                .code
        val deviceToken =
            client
                .post("/api/v1/terminals/pair") {
                    setBody(TextContent("""{"code":"$code","deviceId":"$deviceId"}""", ContentType.Application.Json))
                }.let { testJson.decodeFromString<TerminalDto.PairDeviceResponseDto>(it.bodyAsText()) }
                .deviceToken
        val session = client.post("/api/v1/terminals/session") { header("X-Device-Token", deviceToken) }
        assertEquals(HttpStatusCode.OK, session.status, session.bodyAsText())
        return testJson.decodeFromString<TerminalDto.StationSessionResponseDto>(session.bodyAsText()).accessToken
    }

    private fun poolCashier(
        db: TestDbScope,
        number: String,
    ): EmployeeRecord {
        val emp = db.seed.cashier(employeeNumber = number, username = "u_$number")
        db.seed.joinRotationPool(emp.id)
        return emp
    }

    private fun productId(db: TestDbScope): Long {
        db.seed.defaultVatRates()
        val category = db.seed.category(name = "STO_Cat")
        return db.seed.createProduct(categoryId = category.id, productName = "STO_Prod", productNumber = "STO_P").id
    }

    private suspend fun order(
        client: HttpClient,
        token: String,
        tableId: Long,
        productId: Long,
    ): HttpResponse =
        client.post("/api/orders") {
            bearerAuth(token)
            setBody(
                TextContent(
                    """{"tableInfoId": 0, "tableId": $tableId, "orderItems": [""" +
                        """{"productId": $productId, "unitPrice": "9.99", "quantity": 1}]}""",
                    ContentType.Application.Json,
                ),
            )
        }

    private suspend fun openTable(
        client: HttpClient,
        token: String,
        tableId: Long,
        forEmployeeNumber: String? = null,
    ): HttpResponse {
        val query = forEmployeeNumber?.let { "?forEmployeeNumber=$it" } ?: ""
        return client.get("/api/tables/$tableId/currentSession$query") { bearerAuth(token) }
    }

    private suspend fun problemCode(response: HttpResponse): String? = testJson.decodeFromString<ProblemDetail>(response.bodyAsText()).code

    /** Employee number owning the table's ACTIVE session, or null while it has none. */
    private fun activeOwnerNumber(
        db: TestDbScope,
        tableId: Long,
    ): String? =
        db.sql
            .strings(
                "SELECT e.employee_number FROM table_session s JOIN employees e ON e.employee_id = s.employee_id " +
                    "WHERE s.table_id = ? AND NOT s.completed ORDER BY s.table_session_id LIMIT 1",
                tableId,
            ).firstOrNull()

    @Test
    fun `an order on a free table with round-robin on opens a session owned by the rotated employee`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.terminalDeviceEmployee()
                db.seed.setTseMode(TseMode.SIMULATION)
            },
        ) { client, db ->
            val station = stationToken(client, "sto-order-rotation")
            poolCashier(db, "RR001")
            val product = productId(db)
            val table = db.seed.table(tableNumber = "STO_T1")

            db.seed.withRoundRobinAssignment(true) {
                val response = order(client, station, table.id, product)

                assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
                assertEquals("RR001", activeOwnerNumber(db, table.id))
                val orderedBy = db.sql.string("SELECT e.username FROM t_order o JOIN employees e ON e.employee_id = o.employee_id ORDER BY o.id DESC LIMIT 1")
                assertEquals(TerminalEmployee.USERNAME, orderedBy, "orders stay attributed to the station (spec decision 7)")
            }
        }

    @Test
    fun `an order on a free table is refused without round-robin and on an empty pool`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.terminalDeviceEmployee()
                db.seed.setTseMode(TseMode.SIMULATION)
            },
        ) { client, db ->
            val station = stationToken(client, "sto-order-no-rotation")
            val product = productId(db)
            val table = db.seed.table(tableNumber = "STO_T2")

            db.seed.withRoundRobinAssignment(false) {
                val off = order(client, station, table.id, product)
                assertEquals(HttpStatusCode.Conflict, off.status, off.bodyAsText())
                assertEquals(PosErrorCode.STATION_TABLE_REQUIRES_ROTATION.name, problemCode(off))
                assertNull(activeOwnerNumber(db, table.id), "a refused open must leave the table free")

                db.seed.setRoundRobinAssignment(true)
                val emptyPool = order(client, station, table.id, product)
                assertEquals(HttpStatusCode.Conflict, emptyPool.status, emptyPool.bodyAsText())
                assertEquals(PosErrorCode.ROTATION_POOL_EMPTY.name, problemCode(emptyPool))
                assertNull(activeOwnerNumber(db, table.id))
            }
        }

    @Test
    fun `an order never opens a free takeaway or virtual table`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.terminalDeviceEmployee()
                db.seed.setTseMode(TseMode.SIMULATION)
            },
        ) { client, db ->
            val station = stationToken(client, "sto-order-virtual")
            poolCashier(db, "RR001")
            val product = productId(db)
            val takeaway = db.seed.table(tableNumber = "STO_TAKE", locationTypeId = WellKnownLocationTypes.TAKEAWAY)
            val voucher = db.seed.table(tableNumber = "STO_VOUCH", seats = 0, locationTypeId = WellKnownLocationTypes.VOUCHER)

            db.seed.withRoundRobinAssignment(true) {
                for (tableId in listOf(takeaway.id, voucher.id)) {
                    val response = order(client, station, tableId, product)
                    assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
                    assertEquals(PosErrorCode.STATION_TABLE_VIRTUAL.name, problemCode(response))
                    assertNull(activeOwnerNumber(db, tableId))
                }
            }
        }

    @Test
    fun `an order books onto open takeaway and normal sessions without changing their owner`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.terminalDeviceEmployee()
                db.seed.setTseMode(TseMode.SIMULATION)
            },
        ) { client, db ->
            val station = stationToken(client, "sto-order-open")
            val product = productId(db)
            val openTakeaway =
                db.seed.tableWithSessionAt(tableNumber = "STO_OTAKE", locationTypeId = WellKnownLocationTypes.TAKEAWAY)
            val openNormal = db.seed.tableWithSession(tableNumber = "STO_OT")

            // Off on purpose: reusing an open session must not depend on rotation.
            db.seed.withRoundRobinAssignment(false) {
                for ((tableId, owner) in listOf(
                    openTakeaway.tableId to "TBL_STO_OTAKE",
                    openNormal.tableId to "TBL_STO_OT",
                )) {
                    val response = order(client, station, tableId, product)
                    assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
                    assertEquals(owner, activeOwnerNumber(db, tableId))
                }
            }
        }

    @Test
    fun `opening a table through currentSession follows the same rule`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.terminalDeviceEmployee()
                db.seed.setTseMode(TseMode.SIMULATION)
            },
        ) { client, db ->
            val station = stationToken(client, "sto-current-session")
            val rotatedOwner = poolCashier(db, "RR001")
            val normal = db.seed.table(tableNumber = "STO_CS_T")
            val takeaway = db.seed.table(tableNumber = "STO_CS_TA", locationTypeId = WellKnownLocationTypes.TAKEAWAY)

            db.seed.withRoundRobinAssignment(true) {
                val named = openTable(client, station, normal.id, forEmployeeNumber = "RR001")
                assertEquals(HttpStatusCode.Conflict, named.status, named.bodyAsText())
                assertEquals(PosErrorCode.STATION_TABLE_REQUIRES_ROTATION.name, problemCode(named))

                val virtual = openTable(client, station, takeaway.id)
                assertEquals(HttpStatusCode.Conflict, virtual.status, virtual.bodyAsText())
                assertEquals(PosErrorCode.STATION_TABLE_VIRTUAL.name, problemCode(virtual))

                db.seed.setRoundRobinAssignment(false)
                val off = openTable(client, station, normal.id)
                assertEquals(HttpStatusCode.Conflict, off.status, off.bodyAsText())
                assertEquals(PosErrorCode.STATION_TABLE_REQUIRES_ROTATION.name, problemCode(off))

                db.seed.setRoundRobinAssignment(true)
                val rotated = openTable(client, station, normal.id)
                assertEquals(HttpStatusCode.OK, rotated.status, rotated.bodyAsText())
                assertEquals("RR001", activeOwnerNumber(db, normal.id))
                // The response names the owner by employee number, never by username
                // (`u_RR001` here), which is what the fixture's distinct username catches.
                assertEquals(
                    rotatedOwner.employeeNumber,
                    testJson.decodeFromString<TableSessionDto.TableSessionResponseDto>(rotated.bodyAsText()).employeeNumber,
                )
            }
        }

    @Test
    fun `an order on a free table is refused when the rotated owner is in training mode`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.terminalDeviceEmployee()
                db.seed.setTseMode(TseMode.SIMULATION)
            },
        ) { client, db ->
            val station = stationToken(client, "sto-order-trainee")
            val trainee = poolCashier(db, "RR_TRN")
            db.seed.setTrainingMode(trainee.id, trainingMode = true)
            val product = productId(db)
            val table = db.seed.table(tableNumber = "STO_TRN_T")

            db.seed.withRoundRobinAssignment(true) {
                val response = order(client, station, table.id, product)

                assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
                val problem = testJson.decodeFromString<ProblemDetail>(response.bodyAsText())
                assertEquals(PosErrorCode.TRAINING_MODE_MISMATCH.name, problem.code)
                assertTrue(
                    problem.detail.orEmpty().contains("RR_TRN"),
                    "the refusal names the rotated owner, not a session the operator never saw: ${problem.detail}",
                )
                assertNull(activeOwnerNumber(db, table.id), "a station order must never open a training session")
            }
        }

    /**
     * The station account may not ask for the bill (OS-b — nothing is billed under it); a waiter
     * asks, and the request reaches the rotated owner, never the station.
     */
    @Test
    fun `a billing request on a station-opened table is raised at the till and reaches the rotated owner`() {
        lateinit var terminalId: String
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                terminalId =
                    db.seed
                        .terminalDeviceEmployee()
                        .id
                        .toString()
                db.seed.setTseMode(TseMode.SIMULATION)
            },
        ) { client, db ->
            val station = stationToken(client, "sto-billing-request")
            val owner = poolCashier(db, "RR001")
            db.seed.cashier(employeeNumber = "W002", username = "waiter_w002")
            val product = productId(db)
            val table = db.seed.table(tableNumber = "STO_BILL_T")

            db.seed.withRoundRobinAssignment(true) {
                val opened = order(client, station, table.id, product)
                assertEquals(HttpStatusCode.Created, opened.status, opened.bodyAsText())

                val fromStation = client.post("/api/tables/${table.id}/request-billing") { bearerAuth(station) }
                assertEquals(HttpStatusCode.Forbidden, fromStation.status, fromStation.bodyAsText())
                assertTrue(
                    PendingBillingRequestStore.getForEmployee(owner.id.toString()).isEmpty(),
                    "a refused station request must reach nobody",
                )

                val waiter = TestAuthHelper.loginAs(client, "waiter_w002", deviceId = "sto-till-device")
                val fromTill = client.post("/api/tables/${table.id}/request-billing") { bearerAuth(waiter) }
                assertEquals(HttpStatusCode.OK, fromTill.status, fromTill.bodyAsText())
                assertTrue(
                    PendingBillingRequestStore.getForEmployee(owner.id.toString()).isNotEmpty(),
                    "the rotated owner bills the table, so the request is theirs",
                )
                assertTrue(
                    PendingBillingRequestStore.getForEmployee(terminalId).isEmpty(),
                    "a station cannot bill, so it must never be asked to",
                )
            }
        }
    }
}
