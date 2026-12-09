package org.example.project.service

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.order.ItemTransferHistoryDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.error.PosErrorCode
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.terminalDeviceEmployee
import org.example.project.testutils.seed.platform.withRoundRobinAssignment
import org.example.project.testutils.seed.sales.tableWithSessionAt
import org.example.project.testutils.seed.services.poolEmployee
import org.example.project.testutils.seed.services.rTableService
import org.example.project.testutils.seed.services.rotationAssignmentService
import org.example.project.testutils.seed.services.sessionOwnerId
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertIs
import kotlin.test.assertNull

@Tag("testdb")
class RTableServiceRoundRobinTest {
    /** Minimal stub — the round-robin path never calls OrderItemService methods. */
    private val stubOrderItemService =
        object : OrderItemService {
            override suspend fun getItemForTableSession(
                sessionId: Long,
                itemStatus: String?,
            ) = emptyList<OrderItemDto.OrderItemResponseDto>()

            override suspend fun cancelOrderItems(
                item: List<Long>,
                employeeId: String,
                deviceId: String,
                reason: String?,
                sourceTableId: Long,
            ) = OrderItemDto.OrderItemOperationResultDto(
                affectedItemsCount = 0,
                processedItemIds = emptyList(),
                operationType = "CANCEL",
                message = "stub",
            )

            override suspend fun transferOrderItems(
                item: List<Long>,
                employeeId: String,
                deviceId: String,
                targetTableId: Long,
                currentTableId: Long,
                reason: String?,
                ownerBasisEmployeeId: String,
            ) = OrderItemDto.OrderItemOperationResultDto(
                affectedItemsCount = 0,
                processedItemIds = emptyList(),
                operationType = "TRANSFER",
                message = "stub",
            )

            override suspend fun getCancellations(
                startDate: String,
                endDate: String,
            ) = emptyList<OrderItemDto.CancellationResponseDto>()

            override suspend fun getTransferHistory(tableSessionId: Long) = emptyList<ItemTransferHistoryDto.ItemTransferHistoryResponseDto>()

            override suspend fun getTransfers(
                startDate: String,
                endDate: String,
            ) = emptyList<ItemTransferHistoryDto.ItemTransferHistoryResponseDto>()
        }

    private lateinit var db: TestDbScope
    private val rotationService by lazy { db.rotationAssignmentService() }
    private val service by lazy { db.rTableService(stubOrderItemService, rotationService) }

    @Test
    fun `auto-assigns rotation pool employee in turn when round-robin is on`() {
        testDbApp(
            setupData = {
                db = it
                val emp1 = db.poolEmployee("001")
                val emp2 = db.poolEmployee("002")
                val callerId =
                    db.seed
                        .cashier(employeeNumber = "999", username = "caller")
                        .id
                        .toString()
                val table1 = db.seed.table(tableNumber = "T1")
                val table2 = db.seed.table(tableNumber = "T2")
                val table3 = db.seed.table(tableNumber = "T3")

                runBlocking {
                    db.seed.setRoundRobinAssignment(true)

                    val r1 = service.getOrCreateSessionByTableId(table1.id, callerId, forEmployeeNumber = null)
                    val r2 = service.getOrCreateSessionByTableId(table2.id, callerId, forEmployeeNumber = null)
                    val r3 = service.getOrCreateSessionByTableId(table3.id, callerId, forEmployeeNumber = null)

                    assertEquals(emp1.id.toString(), r1.employeeId)
                    assertEquals(emp2.id.toString(), r2.employeeId)
                    assertEquals(emp1.id.toString(), r3.employeeId) // wraps
                }
            },
        ) { _, _ -> }
    }

    @Test
    fun `forEmployeeNumber overrides round-robin`() {
        testDbApp(
            setupData = {
                db = it
                db.poolEmployee("001")
                val emp2 = db.poolEmployee("002")
                val callerId =
                    db.seed
                        .cashier(employeeNumber = "999", username = "caller")
                        .id
                        .toString()
                val table = db.seed.table(tableNumber = "T_OVR")

                runBlocking {
                    db.seed.setRoundRobinAssignment(true)
                    val resp = service.getOrCreateSessionByTableId(table.id, callerId, forEmployeeNumber = "002")
                    assertEquals(emp2.id.toString(), resp.employeeId)
                }
            },
        ) { _, _ -> }
    }

    @Test
    fun `an order station never opens a takeaway table, even with round-robin on`() {
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            db.poolEmployee("001")
            val station = db.seed.terminalDeviceEmployee()
            val takeaway = db.seed.table(tableNumber = "T_STA_TAKE", locationTypeId = WellKnownLocationTypes.TAKEAWAY)

            db.seed.withRoundRobinAssignment(true) {
                val thrown =
                    runCatching {
                        service.getOrCreateSessionByTableId(takeaway.id, station.id.toString(), forEmployeeNumber = null)
                    }.exceptionOrNull()

                assertEquals(PosErrorCode.STATION_TABLE_VIRTUAL, assertIs<PosException>(thrown).code)
                assertNull(ShopConfigurationManager.getOrderRotationCursor())
            }
        }
    }

    @Test
    fun `an order station cannot name the owner of a free table`() {
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            db.poolEmployee("001")
            val station = db.seed.terminalDeviceEmployee()
            val table = db.seed.table(tableNumber = "T_STA_NAME")

            db.seed.withRoundRobinAssignment(true) {
                val thrown =
                    runCatching {
                        service.getOrCreateSessionByTableId(table.id, station.id.toString(), forEmployeeNumber = "001")
                    }.exceptionOrNull()

                assertEquals(PosErrorCode.STATION_TABLE_REQUIRES_ROTATION, assertIs<PosException>(thrown).code)
                assertNull(ShopConfigurationManager.getOrderRotationCursor())
            }
        }
    }

    @Test
    fun `a station reuses an already-open takeaway session without touching rotation`() {
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            db.poolEmployee("001")
            val station = db.seed.terminalDeviceEmployee()
            val tws = db.seed.tableWithSessionAt(tableNumber = "T_STA_OPEN", locationTypeId = WellKnownLocationTypes.TAKEAWAY)
            val expectedOwnerId = db.sessionOwnerId(tws.sessionId)

            db.seed.withRoundRobinAssignment(true) {
                val resp =
                    service.getOrCreateSessionByTableId(
                        tws.tableId,
                        station.id.toString(),
                        forEmployeeNumber = null,
                    )

                assertEquals(tws.sessionId, resp.id)
                assertEquals(expectedOwnerId.toString(), resp.employeeId)
                assertNull(ShopConfigurationManager.getOrderRotationCursor())
            }
        }
    }

    /**
     * The rotation pick runs inside the open's transaction, so an open that fails after the pick rolls the cursor
     * back. The failure: a FREE table without a session pointer that still has an open training session (an
     * inconsistent row the reuse rule refuses on a training mismatch), opened by a person with round-robin on.
     */
    @Test
    fun `a failed open rolls the cursor back`() {
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            db.poolEmployee("001")
            val callerId =
                db.seed
                    .cashier(employeeNumber = "999", username = "caller")
                    .id
                    .toString()
            // The training session is opened as such (the H2 fixture flipped the flag afterwards), then the table is
            // reset without completing it.
            val orphan = db.seed.tableWithSession(tableNumber = "T_ORPHAN", training = true)
            db.seed.write { db.seed.repository<RTableRepository>().reset(orphan.tableId) }

            db.seed.withRoundRobinAssignment(true) {
                ShopConfigurationManager.setOrderRotationCursor(null)
                val thrown =
                    runCatching {
                        service.getOrCreateSessionByTableId(orphan.tableId, callerId, forEmployeeNumber = null)
                    }.exceptionOrNull()

                assertIs<IllegalStateException>(thrown, "expected the training-mismatch refusal, got $thrown")
                assertNull(ShopConfigurationManager.getOrderRotationCursor(), "the refused open's pick must roll back")
            }
        }
    }
}
