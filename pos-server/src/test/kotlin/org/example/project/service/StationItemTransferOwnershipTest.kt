package org.example.project.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.terminalDeviceEmployee
import org.example.project.testutils.seed.platform.withRoundRobinAssignment
import org.example.project.testutils.seed.services.setRotationPool
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * Item transfer is the third path that can OPEN a table session (spec 2026-09-14). An order station
 * moving items onto a free table never owns the session that opens: the rotation owns it, or the
 * transfer is refused and every item stays on its source table.
 *
 * Every leg that turns round-robin on runs inside `TestSeed.withRoundRobinAssignment`, which resets the
 * process-wide flag in a `finally`. On TestDb.
 */
@Tag("testdb")
@DisplayName("Order station item transfer: session ownership")
class StationItemTransferOwnershipTest {
    private lateinit var db: TestDbScope

    private fun service(): OrderItemService = GlobalContext.get().get()

    /** A cashier `u_<number>` in the rotation pool, created in [training] mode when asked. */
    private fun poolCashier(
        number: String,
        training: Boolean = false,
    ): EmployeeRecord {
        val emp = db.seed.employee(EmployeeRole.CASHIER, employeeNumber = number, username = "u_$number", trainingMode = training)
        return db.setRotationPool(emp.id, inPool = true)
    }

    /** A table with an open (non-training) session holding [count] OPEN items: its id and the item ids. */
    private fun sourceWithItems(
        tableNumber: String,
        count: Int,
    ): Pair<Long, List<Long>> {
        val category = db.seed.category(name = "SIT_Cat")
        val product = db.seed.product(category.id, name = "SIT_Prod", productNumber = "SIT_P")
        val vat = db.seed.defaultVatRates().first()
        val tws = db.seed.tableWithSession(tableNumber = tableNumber)
        val itemIds = (1..count).map { db.seed.orderItem(tws.sessionId, product.id, "9.99", vat, ItemStatus.OPEN) }
        return tws.tableId to itemIds
    }

    private suspend fun transfer(
        station: EmployeeRecord,
        items: List<Long>,
        from: Long,
        to: Long,
    ) = service().transferOrderItems(
        item = items,
        employeeId = station.id.toString(),
        deviceId = "sit-station",
        targetTableId = to,
        currentTableId = from,
    )

    private suspend fun refusal(block: suspend () -> Unit): PosException = assertIs<PosException>(runCatching { block() }.exceptionOrNull())

    /** Employee number owning the table's ACTIVE session, or null while it has none. */
    private fun activeOwnerNumber(tableId: Long): String? =
        db.sql
            .strings(
                "SELECT e.employee_number FROM table_session s JOIN employees e ON e.employee_id = s.employee_id " +
                    "WHERE s.table_id = ? AND s.completed = false ORDER BY s.table_session_id",
                tableId,
            ).firstOrNull()

    /** The tables the given items' sessions belong to. */
    private fun tableIdsOf(items: List<Long>): Set<Long> =
        items
            .map {
                db.sql.long(
                    "SELECT s.table_id FROM t_order_item i JOIN table_session s ON s.table_session_id = i.table_session_id WHERE i.id = ?",
                    it,
                )
            }.toSet()

    @Test
    fun `a station transfer to a free table opens a session owned by the rotated employee`() =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            val station = db.seed.terminalDeviceEmployee()
            poolCashier("RR001")
            val (source, items) = sourceWithItems("SIT_SRC1", count = 2)
            val target = db.seed.table(tableNumber = "SIT_TGT1")

            db.seed.withRoundRobinAssignment(true) {
                transfer(station, items, from = source, to = target.id)
            }

            assertEquals("RR001", activeOwnerNumber(target.id))
            assertEquals(setOf(target.id), tableIdsOf(items))
            assertNull(activeOwnerNumber(source), "moving every item completes the source session")
        }

    @Test
    fun `a station transfer never opens a takeaway table and leaves the items on the source`() =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            val station = db.seed.terminalDeviceEmployee()
            poolCashier("RR001")
            val (source, items) = sourceWithItems("SIT_SRC2", count = 1)
            val takeaway = db.seed.table(tableNumber = "SIT_TAKE", locationTypeId = WellKnownLocationTypes.TAKEAWAY)

            db.seed.withRoundRobinAssignment(true) {
                val refused = refusal { transfer(station, items, from = source, to = takeaway.id) }
                assertEquals(PosErrorCode.STATION_TABLE_VIRTUAL, refused.code)
                assertEquals(HttpStatusCode.Conflict, refused.httpStatus)
            }

            assertNull(activeOwnerNumber(takeaway.id), "a refused transfer must leave the takeaway table free")
            assertEquals(setOf(source), tableIdsOf(items))
        }

    @Test
    fun `a station transfer to an already-open table keeps its owner and does not move the rotation`() =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            val station = db.seed.terminalDeviceEmployee()
            poolCashier("RR001")
            val (source, items) = sourceWithItems("SIT_SRC3", count = 2)
            val target = db.seed.tableWithSession(tableNumber = "SIT_OPEN")
            val moved = items.take(1)

            db.seed.withRoundRobinAssignment(true) {
                transfer(station, moved, from = source, to = target.tableId)
                assertNull(ShopConfigurationManager.getOrderRotationCursor(), "reusing an open session never picks from the rotation")
            }

            assertEquals("TBL_SIT_OPEN", activeOwnerNumber(target.tableId))
            assertEquals(setOf(target.tableId), tableIdsOf(moved))
        }

    @Test
    fun `a station transfer to a free table is refused when the rotated owner is in training mode`() =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            val station = db.seed.terminalDeviceEmployee()
            poolCashier("RR_TRN", training = true)
            val (source, items) = sourceWithItems("SIT_SRC4", count = 1)
            val target = db.seed.table(tableNumber = "SIT_TGT4")

            db.seed.withRoundRobinAssignment(true) {
                val refused = refusal { transfer(station, items, from = source, to = target.id) }
                assertEquals(PosErrorCode.TRAINING_MODE_MISMATCH, refused.code)
                assertEquals(HttpStatusCode.Conflict, refused.httpStatus)
            }

            assertNull(activeOwnerNumber(target.id), "real items must never open a training session")
            assertEquals(setOf(source), tableIdsOf(items))
        }

    @Test
    fun `a manager lent to the station does not become the owner of the table the transfer opens`() =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            val station = db.seed.terminalDeviceEmployee()
            val manager = db.seed.manager()
            poolCashier("RR001")
            val (source, items) = sourceWithItems("SIT_SRC5", count = 1)
            val target = db.seed.table(tableNumber = "SIT_TGT5")

            db.seed.withRoundRobinAssignment(true) {
                // The route hands the service the LENT manager as the actor and the station as whoever asked.
                service().transferOrderItems(
                    item = items,
                    employeeId = manager.id.toString(),
                    deviceId = "sit-station",
                    targetTableId = target.id,
                    currentTableId = source,
                    ownerBasisEmployeeId = station.id.toString(),
                )
            }

            assertEquals("RR001", activeOwnerNumber(target.id), "the rotation, not the approving manager, owns the new session")
        }

    @Test
    fun `a manager in the rotation pool may be picked as the owner by the rotation`() =
        testDbApp(setupData = {
            db = it
            it.seed.shop()
        }) { _, _ ->
            val station = db.seed.terminalDeviceEmployee()
            val manager = db.seed.manager()
            db.setRotationPool(manager.id, inPool = true)
            val (source, items) = sourceWithItems("SIT_SRC6", count = 1)
            val target = db.seed.table(tableNumber = "SIT_TGT6")

            db.seed.withRoundRobinAssignment(true) {
                service().transferOrderItems(
                    item = items,
                    employeeId = manager.id.toString(),
                    deviceId = "sit-station",
                    targetTableId = target.id,
                    currentTableId = source,
                    ownerBasisEmployeeId = station.id.toString(),
                )
            }

            assertEquals(manager.employeeNumber, activeOwnerNumber(target.id))
        }
}
