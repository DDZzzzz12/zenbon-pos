package org.example.project.features.table

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.table.RTableDto
import org.example.project.core.domain.dto.table.RoomElementDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.features.table.domain.service.RTableService
import org.example.project.features.table.domain.service.RoomElementService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.koin.core.context.GlobalContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A table-area write sends its data-change hints only after it has committed, and a write that fails
 * announces nothing. Each test registers an observer SSE connection on [NotificationHub]; the emit is
 * enqueued synchronously, so by the time the suspend service call returns the frames are queued. On TestDb.
 */
@Tag("testdb")
class TableNotificationAfterCommitTest {
    @AfterEach
    fun tearDown() = NotificationHub.resetForTest()

    private data class Hint(
        val type: ChangeEntityType,
        val operation: DataChangeOperation,
        val id: String?,
    )

    private val tableTypes = setOf(ChangeEntityType.ROOM_ELEMENT, ChangeEntityType.RTABLE)

    private suspend fun observe(): Channel<OutgoingFrame> {
        val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
        NotificationHub.addSseConnection(connectionId = "obs", employeeId = "obs", outgoing = out)
        return out
    }

    private fun Channel<OutgoingFrame>.drainHints(): List<Hint> {
        val hints = mutableListOf<Hint>()
        while (true) {
            val frame = tryReceive().getOrNull() ?: break
            val msg = (frame as? OutgoingFrame.Event)?.event?.message
            if (msg is NotificationDto.DataChangeNotificationDto && msg.entityType in tableTypes) {
                hints += Hint(msg.entityType, msg.operation, msg.entityId)
            }
        }
        return hints
    }

    /** The scope of the running test, for the reads below. */
    private lateinit var db: TestDbScope

    private fun <T> inKoin(block: suspend (employeeId: String) -> T) =
        testDbApp(
            setupData = { scope ->
                db = scope
                val manager = scope.seed.manager(employeeNumber = "TBL_MGR", username = "tbl_mgr")
                runBlocking { block(manager.id.toString()) }
            },
        ) { _, _ -> }

    private inline fun <reified T : Any> get(): T = GlobalContext.get().get<T>()

    private fun create(locationTypeId: Long) =
        RoomElementDto.CreateRoomElementRequestDto(
            elementType = "WALL",
            positionX = 1f,
            positionY = 2f,
            width = 3f,
            height = 4f,
            locationTypeId = locationTypeId,
        )

    private fun roomElementErrorRows(): Long = errorRows(ChangeEntityType.ROOM_ELEMENT)

    private fun errorRows(type: ChangeEntityType): Long =
        db.sql.long("SELECT count(*) FROM entry_log WHERE type = ? AND operation = ?", type, LogOperation.ERROR)

    @Test
    fun `a room element create with an unknown location type sends no notification and writes the failure entry-log row`() =
        inKoin { employeeId ->
            val service = get<RoomElementService>()
            val out = observe()

            assertFailsWith<NoSuchElementException> { service.createElement(employeeId, create(locationTypeId = 987_654)) }

            assertEquals(emptyList(), out.drainHints())
            assertEquals(1L, roomElementErrorRows())
        }

    @Test
    fun `a room element create sends exactly one ROOM_ELEMENT CREATED hint after commit`() =
        inKoin { employeeId ->
            val service = get<RoomElementService>()
            val out = observe()

            val created = service.createElement(employeeId, create(WellKnownLocationTypes.INDOOR))

            assertEquals(listOf(Hint(ChangeEntityType.ROOM_ELEMENT, DataChangeOperation.CREATED, created.id.toString())), out.drainHints())
            assertEquals(0L, roomElementErrorRows())
        }

    @Test
    fun `a room element delete of an unknown id sends no hint`() =
        inKoin { employeeId ->
            val service = get<RoomElementService>()
            val out = observe()

            assertFailsWith<org.example.project.infrastructure.errors.PosException> { service.deleteElement(employeeId, 987_654) }

            assertEquals(emptyList(), out.drainHints())
        }

    @Test
    fun `a table create with a duplicate number sends no notification and writes the failure entry-log row`() =
        inKoin { employeeId ->
            val service = get<RTableService>()
            service.createTable(employeeId, RTableDto.CreateRTableRequestDto(tableNumber = "D1", locationTypeId = WellKnownLocationTypes.INDOOR))
            val out = observe()

            val failure =
                assertFailsWith<IllegalArgumentException> {
                    service.createTable(employeeId, RTableDto.CreateRTableRequestDto(tableNumber = "D1", locationTypeId = WellKnownLocationTypes.INDOOR))
                }

            assertEquals("Duplicate table number: D1", failure.message)
            assertEquals(emptyList(), out.drainHints())
            assertEquals(1L, errorRows(ChangeEntityType.RTABLE))
        }

    @Test
    fun `a table update sends exactly one RTABLE UPDATED hint after commit`() =
        inKoin { employeeId ->
            val service = get<RTableService>()
            val created =
                service.createTable(employeeId, RTableDto.CreateRTableRequestDto(tableNumber = "U1", locationTypeId = WellKnownLocationTypes.INDOOR))
            val out = observe()

            service.updateTable(employeeId, created.id, RTableDto.UpdateRTableRequestDto(seats = 6))

            assertEquals(listOf(Hint(ChangeEntityType.RTABLE, DataChangeOperation.UPDATED, created.id.toString())), out.drainHints())
            assertEquals(0L, errorRows(ChangeEntityType.RTABLE))
        }
}
