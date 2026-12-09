package org.example.project.routes

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.features.order.domain.service.OrderService
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.routes.endTableSession
import org.example.project.testutils.seed.tableRecord
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@DisplayName("Order Routes")
@Tag("testdb")
class OrderRoutesTest {
    @Nested
    @DisplayName("GET /api/orders/by-table-session/{tableSessionId}")
    inner class GetOrdersByTableSession {
        @Test
        fun `returns 200 with orders for valid table session`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    db.seed.tableWithSession("T1")
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/orders/by-table-session/1") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
            }

        @Test
        fun `returns 400 for invalid table session ID`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/orders/by-table-session/abc") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns 400 for negative table session ID`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                // Distinct branch from `abc`: -1 parses as a Long, so this exercises the handler's
                // `tableSessionId <= 0` guard rather than the toLongOrNull() null path.
                val response =
                    client.get("/api/orders/by-table-session/-1") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns 401 without auth token`() =
            testDbApp { client, _ ->
                val response = client.get("/api/orders/by-table-session/1")
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }

    @Nested
    @DisplayName("POST /api/orders")
    inner class CreateOrder {
        private val deviceId = "order-routes-device"

        @Test
        fun `invalid table ID returns 400`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    db.seed.fiscalTerminal(deviceId = deviceId, clientId = "TER-ORDER-ROUTES-1")
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)

                val orderJson = """{"tableInfoId": -1, "orderItems": [{"productId": 1, "unitPrice": 9.99, "quantity": 1}]}"""

                val response =
                    client.post("/api/orders") {
                        bearerAuth(token)
                        setBody(TextContent(orderJson, ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        /**
         * The counter row is created by `OrderNumberAllocator.ensureSeeded` before the order transaction; an order
         * transaction that found no row would throw "order_number_sequence not seeded" and answer 500.
         */
        @Test
        fun `the first order on an empty counter is created and numbered 1`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    db.seed.fiscalTerminal(deviceId = deviceId, clientId = "TER-ORDER-ROUTES-FIRST")
                    db.seed.defaultVatRates()
                },
            ) { client, db ->
                val category = db.seed.category(name = "FIRST_Cat")
                val product = db.seed.createProduct(categoryId = category.id, productName = "FIRST_Prod", productNumber = "FIRST_P")
                val table = db.seed.table(tableNumber = "FIRST_T1").id
                assertEquals(0L, db.sql.long("SELECT count(*) FROM order_number_sequence"), "the counter starts empty")
                val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)

                val response =
                    client.post("/api/orders") {
                        bearerAuth(token)
                        setBody(
                            TextContent(
                                """{"tableInfoId": 0, "tableId": $table, "orderItems": [""" +
                                    """{"productId": ${product.id}, "unitPrice": "9.99", "quantity": 1}]}""",
                                ContentType.Application.Json,
                            ),
                        )
                    }

                assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
                val created = testJson.decodeFromString<OrderDto.OrderResponseDto>(response.bodyAsText())
                assertTrue(Regex("ORD-\\d{8}-1").matches(created.orderNumber), created.orderNumber)
                assertEquals(
                    listOf(2L),
                    db.sql.longs("SELECT next_value FROM order_number_sequence"),
                    "one counter row, past the number just issued",
                )
            }

        @Test
        fun `empty items returns 400`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    db.seed.tableWithSession("T1")
                    db.seed.fiscalTerminal(deviceId = deviceId, clientId = "TER-ORDER-ROUTES-2")
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)

                val orderJson = """{"tableInfoId": 1, "orderItems": []}"""

                val response =
                    client.post("/api/orders") {
                        bearerAuth(token)
                        setBody(TextContent(orderJson, ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        // The terminal-capability ceiling in RouteAuthorizationPlugin runs in onCall, BEFORE
        // routing (and therefore before route-level authenticate("auth-jwt")) for the exact
        // transactional routes. A request with no auth at all also carries no resolvable device
        // identity, so it is now refused as "unpaired" (409) rather than reaching the JWT check
        // (401). This is the new, intended ordering for this exact route.
        @Test
        fun `returns 409 without auth (ceiling runs before authentication)`() =
            testDbApp { client, _ ->
                val response =
                    client.post("/api/orders") {
                        contentType(ContentType.Application.Json)
                        setBody("{}")
                    }
                assertEquals(HttpStatusCode.Conflict, response.status)
            }
    }

    @Nested
    @DisplayName("POST /api/orders — completed session guard")
    inner class CreateOrderCompletedSession {
        private val deviceId = "order-completed-session-device"

        @Test
        fun `returns 409 when creating an order for a completed session`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    val tws = db.seed.tableWithSession("T1")
                    db.seed.fiscalTerminal(deviceId = deviceId, clientId = "TER-ORDER-COMPLETED-1")
                    // End the session normally: completed=true, table freed
                    db.seed.endTableSession(tws.sessionId)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
                val orderJson = """{"tableInfoId":1,"orderItems":[{"productId":1,"unitPrice":9.99,"quantity":1}]}"""
                val response =
                    client.post("/api/orders") {
                        bearerAuth(token)
                        setBody(TextContent(orderJson, ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.Conflict, response.status)
            }

        @Test
        fun `does not re-occupy table when creating order for completed session`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    val tws = db.seed.tableWithSession("T1")
                    db.seed.fiscalTerminal(deviceId = deviceId, clientId = "TER-ORDER-COMPLETED-2")
                    db.seed.endTableSession(tws.sessionId) // table freed
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
                val orderJson = """{"tableInfoId":1,"orderItems":[{"productId":1,"unitPrice":9.99,"quantity":1}]}"""
                client.post("/api/orders") {
                    bearerAuth(token)
                    setBody(TextContent(orderJson, ContentType.Application.Json))
                }
                // Verify the table stayed FREE and currentSession stayed null.
                val table =
                    db.sql
                        .rows(
                            "SELECT t.table_status, t.current_table_session_id FROM r_table t " +
                                "JOIN table_session s ON s.table_id = t.table_id WHERE s.table_session_id = 1",
                        ).single()
                val stillFree = table["table_status"] == TableStatus.FREE.name && table["current_table_session_id"] == null
                assertEquals(true, stillFree)
            }
    }

    /**
     * Part D, Task 7 — server-owned session resolution.
     *
     * When the client sends a `tableId`, the server resolves the table's current
     * active session under a table-row lock (creating one if none is active),
     * ignoring any (possibly stale) caller-supplied `tableInfoId`. This removes the
     * root cause of orders attaching to a completed session via a stale session id.
     *
     * These tests drive [OrderService.createOrder] directly (like OpenAmountBroadcastTest)
     * because a full HTTP round-trip needs the whole TSE/print graph; calling the
     * service lets us assert exactly which session the order attached to.
     */
    @Nested
    @DisplayName("POST /api/orders — tableId session resolution (Part D)")
    inner class CreateOrderByTableId {
        private val deviceId = "tableid-resolution-device"

        private fun createTerminal(db: TestDbScope) = db.seed.terminal(this@CreateOrderByTableId.deviceId, "TID-CLIENT")

        private fun oneItem(productId: Long) =
            listOf(
                OrderItemDto.CreateOrderItemRequestDto(
                    productId = productId,
                    unitPrice = "9.99",
                    quantity = 1,
                ),
            )

        @Test
        fun `order with tableId attaches to the table's current active session`() =
            testDbApp(
                setupData = { db ->
                    val manager = db.seed.manager(employeeNumber = "TID_MGR", username = "tid_mgr")
                    val category = db.seed.category(name = "TID_Cat")
                    val product =
                        db.seed.createProduct(
                            categoryId = category.id,
                            productName = "TID_Prod",
                            productNumber = "TID_P",
                        )
                    db.seed.defaultVatRates()
                    val tws = db.seed.tableWithSession(tableNumber = "TID_ACTIVE")
                    createTerminal(db)

                    val service = GlobalContext.get().get<OrderService>()
                    val existingSessionId = tws.sessionId
                    val tableId = tws.tableId

                    val response =
                        runBlocking {
                            service.createOrder(
                                request =
                                    OrderDto.CreateOrderRequestDto(
                                        tableInfoId = existingSessionId,
                                        tableId = tableId,
                                        orderItems = oneItem(product.id),
                                    ),
                                employeeId = manager.id.toString(),
                                deviceId = deviceId,
                                actorCapabilities = emptySet(),
                            )
                        }

                    // The order attached to the table's already-active session, not a new one.
                    val attachedSessionId = db.sql.long("SELECT table_session_id FROM t_order WHERE id = ?", response.orderId)
                    assertEquals(existingSessionId, attachedSessionId)
                },
            ) { _, db -> }

        @Test
        fun `order with tableId opens a fresh session when the table has none`() =
            testDbApp(
                setupData = { db ->
                    val manager = db.seed.manager(employeeNumber = "TID_MGR", username = "tid_mgr")
                    val category = db.seed.category(name = "TID_Cat")
                    val product =
                        db.seed.createProduct(
                            categoryId = category.id,
                            productName = "TID_Prod",
                            productNumber = "TID_P",
                        )
                    db.seed.defaultVatRates()
                    // A FREE table with NO active session.
                    val table = db.seed.table(tableNumber = "TID_FREE")
                    createTerminal(db)

                    val tableId = table.id
                    val sessionsBefore = db.sql.long("SELECT count(*) FROM table_session")

                    val service = GlobalContext.get().get<OrderService>()
                    val response =
                        runBlocking {
                            service.createOrder(
                                request =
                                    OrderDto.CreateOrderRequestDto(
                                        // No prior session exists; tableInfoId is a placeholder the
                                        // server must ignore in favour of tableId.
                                        tableInfoId = 999_999L,
                                        tableId = tableId,
                                        orderItems = oneItem(product.id),
                                    ),
                                employeeId = manager.id.toString(),
                                deviceId = deviceId,
                                actorCapabilities = emptySet(),
                            )
                        }

                    // A brand-new active session was opened and the table is now OCCUPIED.
                    val t = db.seed.tableRecord(tableId)
                    val openId = t.currentSession?.id
                    val occupied = t.tableStatus == TableStatus.OCCUPIED
                    val hasActiveSession = openId != null && !sessionCompleted(db, openId)
                    val sessionsAfter = db.sql.long("SELECT count(*) FROM table_session")
                    assertTrue(occupied, "table should be OCCUPIED after opening a session")
                    assertTrue(hasActiveSession, "table should reference a fresh non-completed session")
                    assertEquals(sessionsBefore + 1, sessionsAfter, "exactly one new session opened")

                    // Order attached to that fresh session.
                    val attachedCompleted = sessionCompleted(db, db.sql.long("SELECT table_session_id FROM t_order WHERE id = ?", response.orderId))
                    assertEquals(false, attachedCompleted)
                },
            ) { _, db -> }

        @Test
        fun `stale completed tableInfoId is ignored when a valid tableId is present`() =
            testDbApp(
                setupData = { db ->
                    val manager = db.seed.manager(employeeNumber = "TID_MGR", username = "tid_mgr")
                    val category = db.seed.category(name = "TID_Cat")
                    val product =
                        db.seed.createProduct(
                            categoryId = category.id,
                            productName = "TID_Prod",
                            productNumber = "TID_P",
                        )
                    db.seed.defaultVatRates()
                    val tws = db.seed.tableWithSession(tableNumber = "TID_STALE")
                    createTerminal(db)

                    val staleSessionId = tws.sessionId
                    val tableId = tws.tableId

                    // Complete (bill) the session: completed=true, table freed. The client
                    // still holds the now-stale session id in tableInfoId.
                    db.seed.endTableSession(staleSessionId)

                    val service = GlobalContext.get().get<OrderService>()
                    // With the OLD behaviour this would attach to the completed session (or 409);
                    // with tableId resolution the server opens/uses the live active session and succeeds.
                    val response =
                        runBlocking {
                            service.createOrder(
                                request =
                                    OrderDto.CreateOrderRequestDto(
                                        tableInfoId = staleSessionId, // STALE — points at completed session
                                        tableId = tableId, // valid — wins
                                        orderItems = oneItem(product.id),
                                    ),
                                employeeId = manager.id.toString(),
                                deviceId = deviceId,
                                actorCapabilities = emptySet(),
                            )
                        }

                    val attachedSessionId = db.sql.long("SELECT table_session_id FROM t_order WHERE id = ?", response.orderId)
                    val attachedCompleted = sessionCompleted(db, attachedSessionId)
                    // The order did NOT attach to the stale completed session, and its session is live.
                    assertNotEquals(staleSessionId, attachedSessionId)
                    assertEquals(false, attachedCompleted, "order must attach to a live (non-completed) session")
                },
            ) { _, db -> }
    }

    private fun sessionCompleted(
        db: TestDbScope,
        sessionId: Long,
    ): Boolean =
        db.sql
            .rows("SELECT completed FROM table_session WHERE table_session_id = ?", sessionId)
            .single()
            .bool("completed")
}
