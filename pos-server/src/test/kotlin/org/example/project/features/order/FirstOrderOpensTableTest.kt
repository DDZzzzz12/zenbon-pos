package org.example.project.features.order

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.error.PosErrorCode
import org.example.project.features.order.domain.service.OrderService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * 2026-09-18 e2e finding #3: a free table is opened ONLY by its first order, in the transaction that
 * books the items, with the explicit-open owner rule (the named waiter, else rotation, else the actor).
 * On TestDb (step 5 S4e): seeded through the repositories, read with plain SQL.
 */
@Tag("testdb")
class FirstOrderOpensTableTest {
    private val deviceId = "fot-device"
    private var managerId = ""
    private var productId = 0L
    private var tableId = 0L

    private fun TestDbScope.setupBase() {
        seed.setTseMode(TseMode.SIMULATION)
        seed.setRoundRobinAssignment(false)
        managerId = seed.manager(employeeNumber = "FOT_MGR", username = "fot_mgr").id.toString()
        seed.cashier(employeeNumber = "FOT_W2", username = "fot_w2")
        val category = seed.category("FOT_Cat")
        productId = seed.product(category.id, "FOT_Prod", "FOT_P", "5.0000").id
        seed.defaultVatRates()
        seed.fiscalTerminal(deviceId, "TERM-FOT")
    }

    private fun order(
        tableId: Long,
        productId: Long,
        forEmployeeNumber: String? = null,
    ) = OrderDto.CreateOrderRequestDto(
        tableInfoId = 0L, // placeholder: ignored when tableId is set
        tableId = tableId,
        forEmployeeNumber = forEmployeeNumber,
        orderItems =
            listOf(
                OrderItemDto.CreateOrderItemRequestDto(productId = productId, unitPrice = "5.0", quantity = 1, discount = 1.0),
            ),
    )

    private fun service() = GlobalContext.get().get<OrderService>()

    private fun TestDbScope.tableStatus(): String? = sql.string("SELECT table_status FROM r_table WHERE table_id = ?", tableId)

    private fun TestDbScope.sessionsOnTable(): Long = sql.long("SELECT count(*) FROM table_session WHERE table_id = ?", tableId)

    @Test
    fun `the first order on a free table opens it, owned by the named waiter`() =
        testDbApp(setupData = { db ->
            db.setupBase()
            tableId = db.seed.table("FOT1").id
        }) { _, db ->
            runBlocking { service().createOrder(order(tableId, productId, "FOT_W2"), managerId, deviceId, actorCapabilities = emptySet()) }

            assertEquals(TableStatus.OCCUPIED.name, db.tableStatus())
            val owner =
                db.sql.string(
                    "SELECT e.employee_number FROM r_table t JOIN table_session s ON s.table_session_id = t.current_table_session_id " +
                        "JOIN employees e ON e.employee_id = s.employee_id WHERE t.table_id = ?",
                    tableId,
                )
            assertEquals("FOT_W2", owner)
        }

    @Test
    fun `an order that fails inside the transaction leaves the table FREE and no session behind`() =
        testDbApp(setupData = { db ->
            db.setupBase()
            tableId = db.seed.table("FOT2").id
        }) { _, db ->
            assertFailsWith<PosException> {
                runBlocking {
                    service().createOrder(
                        order(tableId, productId = 999_999L),
                        managerId,
                        deviceId,
                        actorCapabilities = emptySet(),
                    )
                }
            }

            assertEquals(TableStatus.FREE.name, db.tableStatus())
            assertEquals(0L, db.sessionsOnTable())
        }

    @Test
    fun `a virtual non-takeaway table is never opened by an order`() =
        testDbApp(setupData = { db ->
            db.setupBase()
            tableId = db.seed.table("FOT_QS", locationTypeId = WellKnownLocationTypes.QUICK_SALE).id
        }) { _, db ->
            val ex =
                assertFailsWith<PosException> {
                    runBlocking { service().createOrder(order(tableId, productId), managerId, deviceId, actorCapabilities = emptySet()) }
                }

            assertEquals(PosErrorCode.TABLE_VIRTUAL_NOT_ORDERABLE, ex.code)
            assertEquals(0L, db.sessionsOnTable())
        }
}
