package org.example.project.features.employee

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.encodeToString
import org.example.project.core.domain.dto.employee.EmployeeDto
import org.example.project.core.domain.dto.rotation.RotationDto
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.employee.EmploymentStatus
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.db.Transactor
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.service.EmployeeService
import org.example.project.features.order.data.service.RotationNextNotifier
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.features.order.domain.service.RotationAssignmentService
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.joinRotationPool
import org.example.project.testutils.seed.platform.terminalDeviceEmployee
import org.example.project.testutils.seed.platform.withRoundRobinAssignment
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every change that moves "who is next" publishes it, after the change has committed: the pool flag, an
 * employee leaving ACTIVE, the round-robin toggle, and a station's item transfer that opens a free table.
 * A change that cannot move it (a notes edit) publishes nothing. On TestDb.
 */
@Tag("testdb")
class RotationPublishTriggersTest {
    @AfterEach
    fun tearDown() = NotificationHub.resetForTest()

    private fun employees() = GlobalContext.get().get<EmployeeService>()

    private fun rotation() = GlobalContext.get().get<RotationAssignmentService>()

    private fun TestDbScope.poolCashier(number: String): EmployeeRecord {
        val emp = seed.cashier(employeeNumber = number, username = "u_$number")
        seed.joinRotationPool(emp.id)
        return emp
    }

    private suspend fun observe(): Channel<OutgoingFrame> {
        val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
        NotificationHub.addSseConnection(connectionId = "rpt-obs", employeeId = "rpt-obs", outgoing = out)
        return out
    }

    private fun Channel<OutgoingFrame>.rotationUpdates(): List<NotificationDto.RotationNextUpdateDto> {
        val updates = mutableListOf<NotificationDto.RotationNextUpdateDto>()
        while (true) {
            val frame = tryReceive().getOrNull() ?: break
            val msg = (frame as? OutgoingFrame.Event)?.event?.message
            if (msg is NotificationDto.RotationNextUpdateDto) updates += msg
        }
        return updates
    }

    @Test
    fun settingRotationPoolPublishes() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            db.seed.setRoundRobinAssignment(true)
            val emp = db.seed.cashier(employeeNumber = "RPT_A", username = "u_rpt_a")
            val out = observe()

            employees().setRotationPool(emp.id, enabled = true)

            val updates = out.rotationUpdates()
            assertEquals(1, updates.size)
            assertEquals("RPT_A", updates.single().next?.employeeNumber)
        }

    @Test
    fun deactivatingPoolMemberPublishesAndNextSkipsThem() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            db.seed.setRoundRobinAssignment(true)
            val first = db.poolCashier("RPT_B1")
            val second = db.poolCashier("RPT_B2")
            val nextId = rotation().peekNext()!!.employeeId
            val (leaving, staying) = if (nextId == first.id.toString()) first to second else second to first
            val out = observe()

            employees().changeEmploymentStatus(leaving.id, EmploymentStatus.INACTIVE, null)

            val updates = out.rotationUpdates()
            assertEquals(1, updates.size)
            assertEquals(staying.employeeNumber, updates.single().next?.employeeNumber)
        }

    @Test
    fun changingRoundRobinRuleOffPublishesNullNext() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            db.seed.shop()
            db.seed.setRoundRobinAssignment(true)
            db.poolCashier("RPT_C")
            val token = TestAuthHelper.loginAsAdmin(client)
            val out = observe()

            val response =
                client.put("/api/v1/config/1/order-rules") {
                    bearerAuth(token)
                    setBody(
                        TextContent(
                            testJson.encodeToString(
                                ShopConfigurationDto.UpdateOrderRulesRequestDto(
                                    employeeSelectionOnFreeTable = false,
                                    roundRobinAssignment = false,
                                ),
                            ),
                            ContentType.Application.Json,
                        ),
                    )
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val updates = out.rotationUpdates()
            assertEquals(1, updates.size)
            assertNull(updates.single().next)
        }

    @Test
    fun unrelatedEmployeeEditDoesNotPublish() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            db.seed.setRoundRobinAssignment(true)
            val actor = db.seed.manager(employeeNumber = "RPT_MGR", username = "rpt_mgr")
            val emp = db.poolCashier("RPT_D")
            val out = observe()

            employees().updateEmployee(
                employeeId = emp.id,
                updateData = EmployeeDto.UpdateEmployeeRequestDto(notes = "just a note"),
                userId = actor.id.toString(),
                actorCapabilities = setOf(Capability.EMPLOYEE_WRITE),
            )

            assertTrue(out.rotationUpdates().isEmpty(), "a notes edit cannot move the rotation")
        }

    @Test
    fun updateThatChangesEmploymentStatusPublishes() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            db.seed.setRoundRobinAssignment(true)
            val actor = db.seed.manager(employeeNumber = "RPT_MGR2", username = "rpt_mgr2")
            val emp = db.poolCashier("RPT_E")
            val out = observe()

            employees().updateEmployee(
                employeeId = emp.id,
                updateData = EmployeeDto.UpdateEmployeeRequestDto(employmentStatus = "INACTIVE"),
                userId = actor.id.toString(),
                actorCapabilities = setOf(Capability.EMPLOYEE_WRITE),
            )

            assertEquals(1, out.rotationUpdates().size)
        }

    /**
     * Installs a probe on the notifier that records, for each publish, whether a DB transaction was still
     * open when it computed `next`. An open one means the publish ran before the change committed.
     */
    private suspend fun publishedInsideTransaction(block: suspend () -> Unit): List<Boolean> {
        val real = rotation()
        val seen = mutableListOf<Boolean>()
        RotationNextNotifier.install(
            object : RotationAssignmentService by real {
                override suspend fun peekNext(): RotationDto.EmployeeRefDto? {
                    seen += GlobalContext.get().get<Transactor>().isInTransaction()
                    return real.peekNext()
                }
            },
        )
        try {
            block()
        } finally {
            RotationNextNotifier.install(real)
        }
        return seen
    }

    private fun TestDbScope.statusOf(emp: EmployeeRecord): EmploymentStatus =
        EmploymentStatus.valueOf(sql.string("SELECT employment_status FROM employees WHERE employee_id = ?", emp.id)!!)

    @Test
    fun updateRolledBackAfterTheBlockPublishesNothing() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            db.seed.setRoundRobinAssignment(true)
            val emp = db.poolCashier("RPT_H")
            val out = observe()

            // "not-a-uuid" passes every guard but makes the entry-log write throw AFTER the block, inside
            // the same transaction, so the status change rolls back.
            assertFails {
                employees().updateEmployee(
                    employeeId = emp.id,
                    updateData = EmployeeDto.UpdateEmployeeRequestDto(employmentStatus = "INACTIVE"),
                    userId = "not-a-uuid",
                    actorCapabilities = setOf(Capability.EMPLOYEE_WRITE),
                )
            }

            assertEquals(EmploymentStatus.ACTIVE, db.statusOf(emp), "the change rolled back")
            assertTrue(out.rotationUpdates().isEmpty(), "a rolled-back change must not be announced")
        }

    @Test
    fun deleteRolledBackAfterTheBlockPublishesNothing() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            db.seed.setRoundRobinAssignment(true)
            val emp = db.poolCashier("RPT_I")
            val out = observe()

            assertFails { employees().deleteEmployee(emp.id, userId = "not-a-uuid") }

            assertEquals(EmploymentStatus.ACTIVE, db.statusOf(emp), "the delete rolled back")
            assertTrue(out.rotationUpdates().isEmpty(), "a rolled-back delete must not be announced")
        }

    @Test
    fun employeeWritersPublishOnlyAfterCommit() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            db.seed.setRoundRobinAssignment(true)
            val actor = db.seed.manager(employeeNumber = "RPT_MGR3", username = "rpt_mgr3")
            val a = db.poolCashier("RPT_J1")
            val b = db.poolCashier("RPT_J2")
            val c = db.poolCashier("RPT_J3")
            val d = db.seed.cashier(employeeNumber = "RPT_J4", username = "u_rpt_j4")
            val out = observe()

            val seen =
                publishedInsideTransaction {
                    employees().updateEmployee(
                        employeeId = a.id,
                        updateData = EmployeeDto.UpdateEmployeeRequestDto(employmentStatus = "INACTIVE"),
                        userId = actor.id.toString(),
                        actorCapabilities = setOf(Capability.EMPLOYEE_WRITE),
                    )
                    employees().deleteEmployee(b.id, userId = actor.id.toString())
                    employees().changeEmploymentStatus(c.id, EmploymentStatus.INACTIVE, null)
                    employees().setRotationPool(d.id, enabled = true)
                }

            assertEquals(listOf(false, false, false, false), seen, "every publish must run after its commit")
            // Committed state: only d is still an active pool member, so it is what the last publish names.
            assertEquals(
                "RPT_J4",
                out
                    .rotationUpdates()
                    .last()
                    .next
                    ?.employeeNumber,
            )
        }

    @Test
    fun stationTransferOntoFreeTablePublishesOnce() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            val station = db.seed.terminalDeviceEmployee()
            db.poolCashier("RPT_F")
            val category = db.seed.category(name = "RPT_Cat")
            val product = db.seed.product(categoryId = category.id, name = "RPT_Prod", productNumber = "RPT_P")
            val vat = db.seed.defaultVatRates().first()
            val source = db.seed.tableWithSession(tableNumber = "RPT_SRC")
            val itemId = db.seed.orderItem(source.sessionId, product.id, "9.99", vat, ItemStatus.OPEN)
            val target = db.seed.table(tableNumber = "RPT_TGT")

            db.seed.withRoundRobinAssignment(true) {
                val out = observe()
                GlobalContext.get().get<OrderItemService>().transferOrderItems(
                    item = listOf(itemId),
                    employeeId = station.id.toString(),
                    deviceId = "rpt-station",
                    targetTableId = target.id,
                    currentTableId = source.tableId,
                )
                assertEquals(1, out.rotationUpdates().size)
            }
        }

    @Test
    fun stationTransferOntoOccupiedTableDoesNotPublish() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            val station = db.seed.terminalDeviceEmployee()
            db.poolCashier("RPT_G")
            val category = db.seed.category(name = "RPT_Cat2")
            val product = db.seed.product(categoryId = category.id, name = "RPT_Prod2", productNumber = "RPT_P2")
            val vat = db.seed.defaultVatRates().first()
            val source = db.seed.tableWithSession(tableNumber = "RPT_SRC2")
            val occupied = db.seed.tableWithSession(tableNumber = "RPT_OCC")
            val itemId = db.seed.orderItem(source.sessionId, product.id, "9.99", vat, ItemStatus.OPEN)

            db.seed.withRoundRobinAssignment(true) {
                val out = observe()
                GlobalContext.get().get<OrderItemService>().transferOrderItems(
                    item = listOf(itemId),
                    employeeId = station.id.toString(),
                    deviceId = "rpt-station",
                    targetTableId = occupied.tableId,
                    currentTableId = source.tableId,
                )
                assertTrue(out.rotationUpdates().isEmpty(), "joining an existing session does not rotate")
            }
        }
}
