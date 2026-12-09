package org.example.project.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.domain.service.OrderService
import org.example.project.features.order.domain.service.RotationAssignmentService
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.service.OwnerDecision
import org.example.project.features.table.domain.service.OwnerRequest
import org.example.project.features.table.domain.service.RTableService
import org.example.project.features.table.domain.service.TableSessionOwnerPolicy
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.platform.terminalDeviceEmployee
import org.example.project.testutils.seed.services.currentOwnerNumber
import org.example.project.testutils.seed.services.poolEmployee
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A table opening reports whether the rotation moved on between what the till showed
 * ([OrderDto.CreateOrderRequestDto.expectedNextEmployeeId]) and the pick that actually ran, and it publishes
 * the new "next" only after the opening transaction has committed. On TestDb.
 */
@Tag("testdb")
class RotationShiftedTest {
    private val deviceId = "rs-device"
    private var productId = 0L
    private lateinit var actorId: String
    private lateinit var anna: EmployeeRecord
    private lateinit var ben: EmployeeRecord
    private lateinit var db: TestDbScope

    @AfterEach
    fun tearDown() = NotificationHub.resetForTest()

    private fun orderService() = GlobalContext.get().get<OrderService>()

    private fun policy() = GlobalContext.get().get<TableSessionOwnerPolicy>()

    private fun rotation() = GlobalContext.get().get<RotationAssignmentService>()

    /** Pool of two (Anna, Ben) in pool order, a manager actor outside the pool, round-robin on, cursor reset. */
    private suspend fun setupBase(scope: TestDbScope) {
        db = scope
        db.seed.setTseMode(TseMode.SIMULATION)
        actorId =
            db.seed
                .manager(employeeNumber = "RS_MGR", username = "rs_mgr")
                .id
                .toString()
        val first = db.poolEmployee("RS_A")
        val second = db.poolEmployee("RS_B")
        val category = db.seed.category(name = "RS_Cat")
        productId = db.seed.product(category.id, name = "RS_Prod", productNumber = "RS_P", price = "5.0000").id
        db.seed.defaultVatRates()
        db.seed.fiscalTerminal(deviceId = deviceId, clientId = "TERM-RS")
        db.seed.setRoundRobinAssignment(true)
        // Name them by the rotation's own order, not by an assumption about how the pool sorts.
        val nextId = rotation().peekNext()!!.employeeId
        if (nextId == first.id.toString()) {
            anna = first
            ben = second
        } else {
            anna = second
            ben = first
        }
    }

    private fun order(
        tableId: Long,
        expectedNextEmployeeId: String?,
        forEmployeeNumber: String? = null,
    ) = OrderDto.CreateOrderRequestDto(
        tableInfoId = 0L,
        tableId = tableId,
        forEmployeeNumber = forEmployeeNumber,
        expectedNextEmployeeId = expectedNextEmployeeId,
        orderItems =
            listOf(
                OrderItemDto.CreateOrderItemRequestDto(productId = productId, unitPrice = "5.0", quantity = 1, discount = 1.0),
            ),
    )

    private suspend fun open(
        tableId: Long,
        expected: String?,
        actor: String = actorId,
    ): OrderDto.OrderResponseDto = orderService().createOrder(order(tableId, expected), actor, deviceId, actorCapabilities = emptySet())

    private fun ownerOf(tableId: Long): String = db.currentOwnerNumber(tableId)

    private suspend fun decide(
        tableId: Long,
        actingId: UUID,
        forEmployeeNumber: String?,
        expected: String?,
    ): OwnerDecision {
        val roundRobin = ShopConfigurationManager.isRoundRobinAssignment()
        // A write transaction: a rotated decision advances the cursor, as inside the table open.
        return db.engine.transactor.run(write = true) {
            policy().ownerDecisionForNewSession(
                db.seed.repository<RTableRepository>().findById(tableId)!!,
                OwnerRequest(db.seed.repository<EmployeeRepository>().getEmployeeById(actingId)!!, forEmployeeNumber, expected),
                roundRobin,
            )
        }
    }

    private suspend fun observe(): Channel<OutgoingFrame> {
        val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
        NotificationHub.addSseConnection(connectionId = "rs-obs", employeeId = "rs-obs", outgoing = out)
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

    private val EmployeeRecord.idString: String get() = id.toString()

    @Test
    fun matchingExpectationIsNotShifted() =
        testDbApp(setupData = { runBlocking { setupBase(it) } }) { _, _ ->
            val table = db.seed.table("RS_T1").id

            val response = open(table, expected = anna.idString)

            assertFalse(response.rotationShifted)
            assertNull(response.rotationOwner)
            assertEquals(anna.employeeNumber, ownerOf(table))
        }

    @Test
    fun staleExpectationAssignsRealNextAndFlagsShift() =
        testDbApp(setupData = { runBlocking { setupBase(it) } }) { _, _ ->
            val table = db.seed.table("RS_T2").id
            // The till still shows Anna, but another opening already gave her a table.
            ShopConfigurationManager.setOrderRotationCursor(anna.id)

            val response = open(table, expected = anna.idString)

            assertTrue(response.rotationShifted)
            assertEquals(ben.employeeNumber, response.rotationOwner?.employeeNumber)
            assertEquals(ben.idString, response.rotationOwner?.employeeId)
            assertEquals(ben.employeeNumber, ownerOf(table))
        }

    @Test
    fun noExpectationNeverFlags() =
        testDbApp(setupData = { runBlocking { setupBase(it) } }) { _, _ ->
            val table = db.seed.table("RS_T3").id
            ShopConfigurationManager.setOrderRotationCursor(anna.id)

            val response = open(table, expected = null)

            assertFalse(response.rotationShifted)
            assertNull(response.rotationOwner)
            assertEquals(ben.employeeNumber, ownerOf(table))
        }

    @Test
    fun namedOwnerTakeawayVirtualAndOccupiedNeverRotateOrFlag() =
        testDbApp(setupData = { runBlocking { setupBase(it) } }) { _, _ ->
            val actor = UUID.fromString(actorId)
            val wrong = ben.idString // anna is next, so any rotation would count as shifted
            val normal = db.seed.table("RS_N").id
            val takeaway = db.seed.table("RS_TA", locationTypeId = WellKnownLocationTypes.TAKEAWAY).id
            val virtual = db.seed.table("RS_V", locationTypeId = WellKnownLocationTypes.QUICK_SALE).id

            val named = decide(normal, actor, forEmployeeNumber = ben.employeeNumber, expected = wrong)
            assertEquals(OwnerDecision(named.employee, rotated = false, rotationShifted = false), named)
            assertEquals(ben.employeeNumber, named.employee.employeeNumber)

            val take = decide(takeaway, actor, forEmployeeNumber = null, expected = wrong)
            assertFalse(take.rotated)
            assertFalse(take.rotationShifted)
            assertEquals("RS_MGR", take.employee.employeeNumber)

            val virt = decide(virtual, actor, forEmployeeNumber = null, expected = wrong)
            assertFalse(virt.rotated)
            assertFalse(virt.rotationShifted)

            // Occupied: the session is reused, the policy is never consulted, nothing rotates or flags.
            val occupied = db.seed.tableWithSession(tableNumber = "RS_OCC")
            val out = observe()
            val response = open(occupied.tableId, expected = wrong)
            assertFalse(response.rotationShifted)
            assertNull(response.rotationOwner)
            assertNull(ShopConfigurationManager.peekOrderRotationCursor())
            assertTrue(out.rotationUpdates().isEmpty(), "reusing an open session must not publish")
        }

    @Test
    fun stationOpenRotatesAndReportsRotatedButNoShift() =
        testDbApp(setupData = { runBlocking { setupBase(it) } }) { _, _ ->
            val station = db.seed.terminalDeviceEmployee().id
            val t1 = db.seed.table("RS_S1").id
            val t2 = db.seed.table("RS_S2").id

            val withoutExpectation = decide(t1, station, forEmployeeNumber = null, expected = null)
            assertTrue(withoutExpectation.rotated)
            assertFalse(withoutExpectation.rotationShifted)
            assertEquals(anna.employeeNumber, withoutExpectation.employee.employeeNumber)

            val matching = decide(t2, station, forEmployeeNumber = null, expected = ben.idString)
            assertTrue(matching.rotated)
            assertFalse(matching.rotationShifted)
            assertEquals(ben.employeeNumber, matching.employee.employeeNumber)
        }

    @Test
    fun stationOpenIgnoresAStaleExpectation() =
        testDbApp(setupData = { runBlocking { setupBase(it) } }) { _, _ ->
            val station = db.seed.terminalDeviceEmployee().id
            val table = db.seed.table("RS_S3").id

            // Anna is next, the till showed Ben: a person's open would report a shift, a station's never does.
            val decision = decide(table, station, forEmployeeNumber = null, expected = ben.idString)

            assertTrue(decision.rotated)
            assertFalse(decision.rotationShifted)
            assertEquals(anna.employeeNumber, decision.employee.employeeNumber)
        }

    @Test
    fun twoSimultaneousOpensBothExpectingTheSameEmployeeGetDistinctOwnersAndExactlyOneShift() =
        testDbApp(setupData = { runBlocking { setupBase(it) } }) { _, _ ->
            val t1 = db.seed.table("RS_C1").id
            val t2 = db.seed.table("RS_C2").id
            val expected = anna.idString

            val responses =
                withContext(Dispatchers.IO) {
                    listOf(async { open(t1, expected) }, async { open(t2, expected) }).awaitAll()
                }

            assertNotEquals(ownerOf(t1), ownerOf(t2), "both openings went to the same waiter")
            assertEquals(setOf(anna.employeeNumber, ben.employeeNumber), setOf(ownerOf(t1), ownerOf(t2)))
            assertEquals(1, responses.count { it.rotationShifted }, "exactly one opening lost the race")
            assertEquals(ben.employeeNumber, responses.single { it.rotationShifted }.rotationOwner?.employeeNumber)
        }

    @Test
    fun failedOpenRollsBackCursorAndPublishesNothing() =
        testDbApp(setupData = { runBlocking { setupBase(it) } }) { _, _ ->
            val trainee = db.seed.employee(EmployeeRole.CASHIER, employeeNumber = "RS_TRN", username = "rs_trn", trainingMode = true)
            val table = db.seed.table("RS_F").id
            val cursorBefore = ShopConfigurationManager.peekOrderRotationCursor()
            val out = observe()

            val thrown = runCatching { open(table, expected = anna.idString, actor = trainee.idString) }.exceptionOrNull()

            assertEquals(PosErrorCode.TRAINING_MODE_MISMATCH, assertIs<PosException>(thrown).code)
            assertEquals(cursorBefore, ShopConfigurationManager.peekOrderRotationCursor(), "the pick must roll back with the open")
            assertEquals(anna.idString, rotation().peekNext()?.employeeId)
            assertTrue(out.rotationUpdates().isEmpty(), "a failed open must not publish")
        }

    @Test
    fun successfulRotatedOpenPublishesOnce() =
        testDbApp(setupData = { runBlocking { setupBase(it) } }) { _, _ ->
            val table = db.seed.table("RS_P1").id
            val out = observe()

            open(table, expected = anna.idString)

            val updates = out.rotationUpdates()
            assertEquals(1, updates.size)
            assertEquals(ben.employeeNumber, updates.single().next?.employeeNumber)
        }

    @Test
    fun legacySessionOpenPublishesOnlyWhenRotated() =
        testDbApp(setupData = { runBlocking { setupBase(it) } }) { _, _ ->
            val tables = GlobalContext.get().get<RTableService>()
            val rotated = db.seed.table("RS_L1").id
            val named = db.seed.table("RS_L2").id
            val out = observe()

            tables.getOrCreateSessionByTableId(named, actorId, forEmployeeNumber = ben.employeeNumber)
            assertTrue(out.rotationUpdates().isEmpty(), "a named owner does not rotate, so nothing is published")

            tables.getOrCreateSessionByTableId(rotated, actorId, forEmployeeNumber = null)
            val updates = out.rotationUpdates()
            assertEquals(1, updates.size)
            assertEquals(ben.employeeNumber, updates.single().next?.employeeNumber)
        }
}
