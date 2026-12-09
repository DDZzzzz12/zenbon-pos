package org.example.project.features.reservation

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.reservation.ReservationDto
import org.example.project.features.reservation.domain.service.ReservationService
import org.example.project.features.reservation.domain.service.TableAssignmentService
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.koin.core.context.GlobalContext
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Equal candidate tables are decided by the lower `table_id`: auto-assign picks it, and the availability check
 * lists tables in `table_id` order. The table numbers run against the ids, so an order by number would fail.
 * Runs the real services.
 */
@Tag("testdb")
class ReservationTableOrderTest {
    @Test
    fun `auto-assign picks the lower table id among equal free tables`() {
        var firstId = 0L
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                val admin = db.seed.admin()
                firstId = db.seed.table("B", 4).id
                db.seed.table("A", 4)
                val koin = GlobalContext.get()
                runBlocking {
                    val reservations: ReservationService = koin.get()
                    val assignments: TableAssignmentService = koin.get()
                    val employee = admin.id.toString()
                    val reservation =
                        reservations.create(
                            employee,
                            ReservationDto.CreateRequestDto(
                                guestName = "Guest",
                                partySize = 2,
                                reservationDate = "2026-03-20",
                                reservationTime = "19:00",
                            ),
                        )
                    val assigned = assignments.autoAssign(reservation.id, employee).new.single()
                    assertEquals(firstId.toString(), assigned.tableId)
                    assertEquals("B", assigned.tableNumber)
                }
            },
        ) { _, db -> }
    }

    @Test
    fun `availability lists the available tables in table id order`() {
        val ids = mutableListOf<Long>()
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                db.seed.admin()
                listOf("T3", "T1", "T2").forEach { ids += db.seed.table(it, 4).id }
                val koin = GlobalContext.get()
                runBlocking {
                    val reservations: ReservationService = koin.get()
                    val details = reservations.checkAvailability("2026-03-20", "19:00", 2).availableTableDetails
                    assertEquals(ids.map { it.toString() }, details.map { it.tableId })
                    assertEquals(listOf("T3", "T1", "T2"), details.map { it.tableNumber })
                }
            },
        ) { _, db -> }
    }
}
