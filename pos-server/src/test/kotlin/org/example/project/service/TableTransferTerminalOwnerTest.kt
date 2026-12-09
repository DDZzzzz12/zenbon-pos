package org.example.project.service

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.order.ItemTransferHistoryDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.table.RTableDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.platform.terminalDeviceEmployee
import org.example.project.testutils.seed.services.currentOwnerNumber
import org.example.project.testutils.seed.services.currentSessionId
import org.example.project.testutils.seed.services.rTableService
import org.example.project.testutils.seed.services.sessionOwnerId
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Spec 2026-09-14 (station-table-session-ownership design): `RTableServiceImpl.transferTable` re-assigns
 * an EXISTING session, so it needs its own terminal-account guard even though §§4.1-4.2 already cover
 * every path that STARTS one. A manager must not be able to hand a table's session to the shared
 * order-station employee. On TestDb.
 */
@Tag("testdb")
class TableTransferTerminalOwnerTest {
    /** Minimal stub — transferTable never calls OrderItemService methods. */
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
    private val service by lazy { db.rTableService(stubOrderItemService) }

    @Test
    fun `transferring a table's session to the terminal account is refused and the owner is unchanged`() =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            val terminal = db.seed.terminalDeviceEmployee()
            val manager = db.seed.manager()
            val tws = db.seed.tableWithSession(tableNumber = "TRXFER")
            val originalOwnerId = db.sessionOwnerId(tws.sessionId)

            val thrown =
                runCatching {
                    runBlocking {
                        service.transferTable(
                            sourceTableId = tws.tableId,
                            request =
                                RTableDto.TransferTableRequestDto(
                                    targetTableId = tws.tableId,
                                    targetEmployeeNumber = terminal.employeeNumber,
                                    reason = "Test",
                                ),
                            managerId = manager.id.toString(),
                        )
                    }
                }.exceptionOrNull()

            assertIs<PosException>(thrown)
            assertEquals(PosErrorCode.VALIDATION_FAILED, thrown.code)

            val currentOwnerId = db.sessionOwnerId(checkNotNull(db.currentSessionId(tws.tableId)))
            assertEquals(originalOwnerId, currentOwnerId, "a refused transfer must leave the session's owner unchanged")
        }

    @Test
    fun `transferring a session to a FREE table with the terminal account as target is refused and the session stays put`() =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            val terminal = db.seed.terminalDeviceEmployee()
            val manager = db.seed.manager()
            val tws = db.seed.tableWithSession(tableNumber = "TRXFER")
            val freeTable = db.seed.table(tableNumber = "TRXFREE")
            val originalOwnerId = db.sessionOwnerId(tws.sessionId)
            val originalSessionId = tws.sessionId

            val thrown =
                runCatching {
                    runBlocking {
                        service.transferTable(
                            sourceTableId = tws.tableId,
                            request =
                                RTableDto.TransferTableRequestDto(
                                    targetTableId = freeTable.id,
                                    targetEmployeeNumber = terminal.employeeNumber,
                                    reason = "Test",
                                ),
                            managerId = manager.id.toString(),
                        )
                    }
                }.exceptionOrNull()

            assertIs<PosException>(thrown)
            assertEquals(PosErrorCode.VALIDATION_FAILED, thrown.code)

            val sourceSession = db.currentSessionId(tws.tableId)
            assertEquals(originalSessionId, sourceSession, "the session must still be on the source table")
            assertEquals(
                originalOwnerId,
                sourceSession?.let { db.sessionOwnerId(it) },
                "a refused move-to-free-table transfer must leave the session's owner unchanged",
            )
        }

    @Test
    fun `a reason of exactly 500 characters still transfers into an occupied table and the session notes stay within the column`() =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            val manager = db.seed.manager()
            val source = db.seed.tableWithSession(tableNumber = "TRSRC")
            val target = db.seed.tableWithSession(tableNumber = "TRTGT")
            db.seed.orderItemInSession(source.sessionId, ItemStatus.OPEN)
            val ownerNumber = db.currentOwnerNumber(target.tableId)
            val reason = "x".repeat(500)

            runBlocking {
                service.transferTable(
                    sourceTableId = source.tableId,
                    request =
                        RTableDto.TransferTableRequestDto(
                            targetTableId = target.tableId,
                            targetEmployeeNumber = ownerNumber,
                            reason = reason,
                        ),
                    managerId = manager.id.toString(),
                )
            }

            val note = db.sql.string("SELECT note FROM table_session WHERE table_session_id = ?", checkNotNull(db.currentSessionId(target.tableId)))
            assertEquals(500, note?.length, "the note is capped at the varchar(500) column, the reason itself is untouched")
        }
}
