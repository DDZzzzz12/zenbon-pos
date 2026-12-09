package org.example.project.features.table

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.table.RTableDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.features.table.domain.models.RTableValues
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.service.RTableService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.boolOrNull
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.floatOrNull
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.openSession
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.toDecimalString
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The table reads (`getTableById`, `getAllTables`, `searchTables`, `getTablesUpdatedAfter`) answer, field by field,
 * what the Exposed entity mapper `RTable.toResponse()` plus the Exposed `SUM` open amount answered. The floor: an
 * occupied training table with open and paid lines, a FREE table, an inactive table and a virtual table.
 *
 * On TestDb (step 5 S4c) the reference side is a plain SQL read of the same columns the entity mapper read (the table,
 * its location type, its current session, the session owner's number) and of the same `SUM` over the OPEN lines,
 * built into the DTO the way the mapper built it; the entity itself is no longer available.
 */
@Tag("testdb")
class TableReadParityTest {
    private data class Floor(
        val occupied: Long,
        val free: Long,
        val inactive: Long,
        val virtual: Long,
    ) {
        val all = listOf(occupied, free, inactive, virtual)
    }

    private fun TestDbScope.seedFloor(): Floor {
        val trainee = seed.employee(EmployeeRole.CASHIER, "TRP_EMP", "trp_emp", trainingMode = true)
        val category = seed.category(name = "TRP_Cat")
        val product = seed.product(categoryId = category.id, name = "TRP_Prod", productNumber = "TRP_P")
        val vat = seed.defaultVatRates().first()

        val occupied = seed.table("TRP_OCC", seats = 6)
        val free = seed.table("TRP_FREE", seats = null)
        val inactive = seed.table("TRP_INACT")
        seed.write { seed.repository<RTableRepository>().deactivate(inactive.id) }
        val virtual = seed.table("TRP_VIRT", locationTypeId = WellKnownLocationTypes.QUICK_SALE)

        seed.write {
            seed.repository<RTableRepository>().update(
                occupied.id,
                RTableValues("TRP_OCC", 6, occupied.locationTypeId, TableStatus.FREE, 0.1f, 1234.5677f, 90f, 7.25f, 0.5f, assignmentPriority = 3),
            )
        }
        val session = seed.openSession(occupied.id, trainee.id, training = trainee.trainingMode)
        listOf("0.10" to ItemStatus.OPEN, "0.20" to ItemStatus.OPEN, "3.00" to ItemStatus.PAID).forEach { (price, status) ->
            seed.orderItem(session, product.id, price, vat, status)
        }
        return Floor(occupied.id, free.id, inactive.id, virtual.id)
    }

    /** What the reads answered before: the mapper's fields plus the open amount of a `SUM`, from plain SQL. */
    private fun TestDbScope.legacyResponse(id: Long): RTableDto.RTableResponseDto {
        val row =
            sql
                .rows(
                    "SELECT t.table_id, t.table_number, t.seats, t.location_type_id, t.table_status, t.current_table_session_id, " +
                        "t.position_x, t.position_y, t.rotation, t.width, t.height, t.is_active, t.assignment_priority, t.is_system, " +
                        "l.name, l.english_name, l.chinese_name, l.is_virtual, l.is_takeaway, s.is_training, e.employee_number " +
                        "FROM r_table t JOIN location_types l ON l.id = t.location_type_id " +
                        "LEFT JOIN table_session s ON s.table_session_id = t.current_table_session_id " +
                        "LEFT JOIN employees e ON e.employee_id = s.employee_id WHERE t.table_id = ?",
                    id,
                ).single()
        val sessionId = row.longOrNull("current_table_session_id")
        return RTableDto
            .RTableResponseDto(
                id = row.long("table_id"),
                tableNumber = row["table_number"] as String,
                seats = row.longOrNull("seats")?.toInt(),
                locationTypeId = row.long("location_type_id"),
                locationTypeName = row["name"] as String,
                locationTypeEnglishName = row["english_name"] as String,
                locationTypeChineseName = row["chinese_name"] as String,
                isVirtual = row.bool("is_virtual"),
                isTakeaway = row.bool("is_takeaway"),
                tableStatus = row["table_status"] as String,
                currentSessionId = sessionId,
                hasActiveSession = sessionId != null,
                positionX = row.floatOrNull("position_x"),
                positionY = row.floatOrNull("position_y"),
                rotation = row.floatOrNull("rotation"),
                width = row.floatOrNull("width"),
                height = row.floatOrNull("height"),
                currentEmployeeNumber = row["employee_number"] as String?,
                isTraining = row.boolOrNull("is_training") ?: false,
                isActive = row.bool("is_active"),
                assignmentPriority = row.long("assignment_priority").toInt(),
                isSystem = row.bool("is_system"),
            ).copy(openAmount = sessionId?.let { legacyOpenAmount(it) })
    }

    private fun TestDbScope.legacyOpenAmount(sessionId: Long): String? =
        // Summed in BigDecimal, not with SQL SUM: SQLite stores the price as TEXT and its SUM answers a Double.
        sql
            .rows("SELECT final_price FROM t_order_item WHERE table_session_id = ? AND item_status = ?", sessionId, ItemStatus.OPEN)
            .map { it.decimal("final_price") }
            .fold(BigDecimal.ZERO, BigDecimal::add)
            .takeIf { it > BigDecimal.ZERO }
            ?.toDecimalString()

    private fun TestDbScope.assertParity(
        expectedIds: List<Long>,
        actual: List<RTableDto.RTableResponseDto>,
        floor: Floor,
        read: String,
    ) {
        val ours = actual.filter { it.id in floor.all }.associateBy { it.id }
        assertEquals(expectedIds.toSet(), ours.keys, "$read: which floor tables are returned")
        expectedIds.forEach { id -> assertEquals(legacyResponse(id), ours.getValue(id), "$read: table $id") }
    }

    @Test
    fun `table reads equal the entity mapper plus the legacy open amount`() {
        testDbApp(
            setupData = { db ->
                val floor = db.seedFloor()
                val service = GlobalContext.get().get<RTableService>()
                runBlocking {
                    floor.all.forEach { id -> assertEquals(db.legacyResponse(id), service.getTableById(id), "getTableById($id)") }
                    val occupied = service.getTableById(floor.occupied)
                    assertEquals("0.30", occupied.openAmount)
                    assertTrue(occupied.isTraining)
                    assertEquals("TRP_EMP", occupied.currentEmployeeNumber)

                    val active = listOf(floor.occupied, floor.free, floor.virtual)
                    db.assertParity(active, service.getAllTables(null, null).tables, floor, "getAllTables")
                    db.assertParity(floor.all, service.getAllTables(null, null, includeInactive = true).tables, floor, "getAllTables(inactive)")

                    val nonVirtual = listOf(floor.occupied, floor.free)
                    db.assertParity(nonVirtual, service.searchTables("TRP", 10, false).tables, floor, "searchTables")
                    db.assertParity(
                        nonVirtual + floor.inactive,
                        service.searchTables("TRP", 10, true).tables,
                        floor,
                        "searchTables(inactive)",
                    )

                    val since = LocalDateTime(2000, 1, 1, 0, 0).toString()
                    db.assertParity(nonVirtual + floor.inactive, service.getTablesUpdatedAfter(since), floor, "getTablesUpdatedAfter")
                }
            },
        ) { _, _ -> }
    }
}
