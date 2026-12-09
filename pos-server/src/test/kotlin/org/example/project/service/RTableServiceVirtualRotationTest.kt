package org.example.project.service

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.order.ItemTransferHistoryDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.error.PosErrorCode
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.services.poolEmployee
import org.example.project.testutils.seed.services.rTableService
import org.example.project.testutils.seed.services.rotationAssignmentService
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertFailsWith

/** The table service's round-robin open on virtual and normal tables, on TestDb. */
@Tag("testdb")
class RTableServiceVirtualRotationTest {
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

    /**
     * A virtual table (QUICK_SALE / VOUCHER) refuses to open a session at all since E2E-2026-09-18
     * #4: such a session is unreachable from any floor plan and wedges the Z-Bon. The rotation
     * invariant this test was written for still holds — the refusal must not burn a pool employee,
     * so the cursor stays where it was.
     */
    @Test
    fun `virtual table refuses to open a session and does not advance the rotation cursor`() {
        testDbApp(
            setupData = {
                db = it
                db.poolEmployee("001")
                db.poolEmployee("002")
                val caller = db.seed.cashier(employeeNumber = "999", username = "caller")
                // QUICK_SALE is a virtual location type (isVirtual = true)
                val virtualTable =
                    db.seed.table(
                        tableNumber = "QS1",
                        seats = 0,
                        locationTypeId = WellKnownLocationTypes.QUICK_SALE,
                    )

                runBlocking {
                    db.seed.setRoundRobinAssignment(true)

                    val refusal =
                        assertFailsWith<PosException> {
                            service.getOrCreateSessionByTableId(
                                virtualTable.id,
                                caller.id.toString(),
                                forEmployeeNumber = null,
                            )
                        }

                    assertEquals(PosErrorCode.TABLE_VIRTUAL_NOT_ORDERABLE, refusal.code)
                    // Cursor untouched — a refused open must not consume a pool employee.
                    assertEquals(null, ShopConfigurationManager.getOrderRotationCursor())
                }
            },
        ) { _, _ -> }
    }

    @Test
    fun `non-virtual table with round-robin still picks rotation employee`() {
        testDbApp(
            setupData = {
                db = it
                val emp1 = db.poolEmployee("001")
                db.poolEmployee("002")
                val caller = db.seed.cashier(employeeNumber = "999", username = "caller")
                val table = db.seed.table(tableNumber = "T_INDOOR") // INDOOR = non-virtual

                runBlocking {
                    db.seed.setRoundRobinAssignment(true)
                    val resp =
                        service.getOrCreateSessionByTableId(
                            table.id,
                            caller.id.toString(),
                            forEmployeeNumber = null,
                        )
                    assertEquals(emp1.id.toString(), resp.employeeId)
                    assertEquals(emp1.id, ShopConfigurationManager.getOrderRotationCursor())
                }
            },
        ) { _, _ -> }
    }

    @Test
    fun `concurrent opens of the same free table create exactly one session`() {
        testDbApp(
            setupData = {
                db = it
                val emp1 = db.poolEmployee("001")
                db.poolEmployee("002")
                val caller = db.seed.cashier(employeeNumber = "999", username = "caller")
                val table = db.seed.table(tableNumber = "RACE_T")

                runBlocking {
                    db.seed.setRoundRobinAssignment(true)

                    // Fire several concurrent opens of the SAME free table.
                    // The r_table row lock serializes these (TestDb is real Postgres).
                    val results =
                        coroutineScope {
                            (1..5)
                                .map {
                                    async {
                                        service.getOrCreateSessionByTableId(
                                            table.id,
                                            caller.id.toString(),
                                            forEmployeeNumber = null,
                                        )
                                    }
                                }.awaitAll()
                        }

                    val activeCount = db.sql.long("SELECT COUNT(*) FROM table_session WHERE table_id = ? AND completed = false", table.id)
                    assertEquals(1L, activeCount)
                    // All callers get the same session id
                    assertEquals(1, results.map { it.id }.toSet().size)
                    // Cursor advanced exactly once (to the first pool employee)
                    assertEquals(emp1.id, ShopConfigurationManager.getOrderRotationCursor())
                }
            },
        ) { _, _ -> }
    }
}
