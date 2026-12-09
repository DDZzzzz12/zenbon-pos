package org.example.project.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.error.PosErrorCode
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.table.data.service.TableSessionOwnerPolicyImpl
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.service.OwnerRequest
import org.example.project.features.table.domain.service.TableSessionOwnerPolicy
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.terminalDeviceEmployee
import org.example.project.testutils.seed.platform.withRoundRobinAssignment
import org.example.project.testutils.seed.services.poolEmployee
import org.example.project.testutils.seed.services.rotationAssignmentService
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** Spec 2026-09-14 §3 for a terminal role, and the unchanged resolution for a person. On TestDb. */
@Tag("testdb")
class TableSessionOwnerPolicyTest {
    private lateinit var db: TestDbScope
    private lateinit var policy: TableSessionOwnerPolicy
    private val tables get() = db.seed.repository<RTableRepository>()
    private val employees get() = db.seed.repository<EmployeeRepository>()

    /** Binds this test's database, seeds its shop and builds the policy on it (the TestDb twin of the bridge-built field). */
    private fun on(scope: TestDbScope) {
        db = scope
        policy = TableSessionOwnerPolicyImpl(employees = scope.seed.repository(), rotationAssignmentService = scope.rotationAssignmentService())
        scope.seed.shop()
    }

    /** The policy as its callers run it: round-robin read first, then inside one transaction, on records read in it. */
    private suspend fun newSessionOwner(
        tableId: Long,
        actingId: UUID,
        forEmployeeNumber: String? = null,
    ): String {
        val roundRobin = ShopConfigurationManager.isRoundRobinAssignment()
        return db.engine.transactor.run(write = true) {
            policy
                .ownerDecisionForNewSession(tables.findById(tableId)!!, OwnerRequest(employees.getEmployeeById(actingId)!!, forEmployeeNumber), roundRobin)
                .employee.employeeNumber
        }
    }

    private suspend fun bookingOwner(
        tableId: Long,
        actingId: UUID,
    ): String {
        val roundRobin = ShopConfigurationManager.isRoundRobinAssignment()
        return db.engine.transactor.run(write = true) {
            policy.ownerDecisionForBookingOpen(tables.findById(tableId)!!, employees.getEmployeeById(actingId)!!, roundRobin).employee.employeeNumber
        }
    }

    private suspend fun rejection(block: suspend () -> Unit): PosErrorCode {
        val thrown = runCatching { block() }.exceptionOrNull()
        return assertIs<PosException>(thrown, "expected a PosException, got $thrown").code
    }

    @Test
    fun `a station on a free normal table with round-robin on is owned by the rotation pick`() =
        testDbApp(setupData = { on(it) }) { _, _ ->
            db.poolEmployee("001")
            val station = db.seed.terminalDeviceEmployee()
            val table = db.seed.table(tableNumber = "P_NORMAL")

            db.seed.withRoundRobinAssignment(true) {
                assertEquals("001", newSessionOwner(table.id, station.id))
                assertEquals("001", bookingOwner(table.id, station.id))
            }
        }

    @Test
    fun `a station never opens a takeaway or virtual table, and that answer wins over a named owner`() =
        testDbApp(setupData = { on(it) }) { _, _ ->
            db.poolEmployee("001")
            val station = db.seed.terminalDeviceEmployee()
            val takeaway = db.seed.table(tableNumber = "P_TAKE", locationTypeId = WellKnownLocationTypes.TAKEAWAY)
            val voucher = db.seed.table(tableNumber = "P_VOUCH", seats = 0, locationTypeId = WellKnownLocationTypes.VOUCHER)

            db.seed.withRoundRobinAssignment(true) {
                assertEquals(PosErrorCode.STATION_TABLE_VIRTUAL, rejection { newSessionOwner(takeaway.id, station.id) })
                assertEquals(PosErrorCode.STATION_TABLE_VIRTUAL, rejection { newSessionOwner(voucher.id, station.id) })
                assertEquals(
                    PosErrorCode.STATION_TABLE_VIRTUAL,
                    rejection { newSessionOwner(takeaway.id, station.id, forEmployeeNumber = "001") },
                )
                assertEquals(PosErrorCode.STATION_TABLE_VIRTUAL, rejection { bookingOwner(voucher.id, station.id) })
                assertNull(ShopConfigurationManager.getOrderRotationCursor(), "a refused open must not advance the rotation")
            }
        }

    @Test
    fun `a station cannot name the owner of a free table`() =
        testDbApp(setupData = { on(it) }) { _, _ ->
            db.poolEmployee("001")
            val station = db.seed.terminalDeviceEmployee()
            val table = db.seed.table(tableNumber = "P_NAMED")

            db.seed.withRoundRobinAssignment(true) {
                assertEquals(
                    PosErrorCode.STATION_TABLE_REQUIRES_ROTATION,
                    rejection { newSessionOwner(table.id, station.id, forEmployeeNumber = "001") },
                )
                assertNull(ShopConfigurationManager.getOrderRotationCursor())
            }
        }

    @Test
    fun `a station cannot open a free table with round-robin off`() =
        testDbApp(setupData = { on(it) }) { _, _ ->
            db.poolEmployee("001")
            val station = db.seed.terminalDeviceEmployee()
            val table = db.seed.table(tableNumber = "P_OFF")
            // Row 1 (takeaway/virtual) wins over row 4 (round-robin off) even with rotation off.
            val takeaway = db.seed.table(tableNumber = "P_OFF_TA", locationTypeId = WellKnownLocationTypes.TAKEAWAY)
            db.seed.setRoundRobinAssignment(false)

            assertEquals(PosErrorCode.STATION_TABLE_REQUIRES_ROTATION, rejection { newSessionOwner(table.id, station.id) })
            assertEquals(PosErrorCode.STATION_TABLE_REQUIRES_ROTATION, rejection { bookingOwner(table.id, station.id) })
            assertEquals(PosErrorCode.STATION_TABLE_VIRTUAL, rejection { newSessionOwner(takeaway.id, station.id) })
        }

    @Test
    fun `a station on an empty pool gets ROTATION_POOL_EMPTY`() =
        testDbApp(setupData = { on(it) }) { _, _ ->
            val station = db.seed.terminalDeviceEmployee()
            val table = db.seed.table(tableNumber = "P_EMPTY")

            db.seed.withRoundRobinAssignment(true) {
                assertEquals(PosErrorCode.ROTATION_POOL_EMPTY, rejection { newSessionOwner(table.id, station.id) })
            }
        }

    @Test
    fun `a person resolves exactly as before, and a booking open never rotates a person`() =
        testDbApp(setupData = { on(it) }) { _, _ ->
            db.poolEmployee("001")
            val caller = db.seed.cashier(employeeNumber = "999", username = "caller")
            val normal = db.seed.table(tableNumber = "P_PERSON")
            val quickSale = db.seed.table(tableNumber = "P_PER_QS", seats = 0, locationTypeId = WellKnownLocationTypes.QUICK_SALE)

            db.seed.withRoundRobinAssignment(true) {
                assertEquals("001", newSessionOwner(normal.id, caller.id, forEmployeeNumber = "001"))
                assertEquals("001", newSessionOwner(normal.id, caller.id))
                assertEquals("999", newSessionOwner(quickSale.id, caller.id))
                assertEquals("999", bookingOwner(normal.id, caller.id))
            }

            assertEquals("999", newSessionOwner(normal.id, caller.id))
        }

    @Test
    fun `a person opening a free takeaway table owns it and the rotation does not move`() =
        testDbApp(setupData = { on(it) }) { _, _ ->
            // T9-18: the seeded takeaway location ("Abholung") is takeaway but NOT virtual, so an
            // isVirtual-only exemption let every pickup order burn a waiter's turn.
            db.poolEmployee("001")
            db.poolEmployee("002")
            val caller = db.seed.cashier(employeeNumber = "999", username = "caller_take")
            val takeaway = db.seed.table(tableNumber = "P_PER_TA", locationTypeId = WellKnownLocationTypes.TAKEAWAY)
            val normal = db.seed.table(tableNumber = "P_PER_TA_N")
            ShopConfigurationManager.setOrderRotationCursor(null)

            db.seed.withRoundRobinAssignment(true) {
                assertEquals("999", newSessionOwner(takeaway.id, caller.id))
                assertNull(ShopConfigurationManager.getOrderRotationCursor(), "a takeaway open must not advance the rotation")
                assertEquals("001", newSessionOwner(normal.id, caller.id), "the next dining table gets whoever was next")
            }
        }

    @Test
    fun `a person cannot name the terminal account as the owner of a new session`() =
        testDbApp(setupData = { on(it) }) { _, _ ->
            val caller = db.seed.cashier(employeeNumber = "999", username = "caller_term")
            val station = db.seed.terminalDeviceEmployee()
            val table = db.seed.table(tableNumber = "P_TERMOWN")

            val thrown =
                runCatching {
                    newSessionOwner(table.id, caller.id, forEmployeeNumber = station.employeeNumber)
                }.exceptionOrNull()
            val posException = assertIs<PosException>(thrown, "expected a PosException, got $thrown")
            assertEquals(PosErrorCode.VALIDATION_FAILED, posException.code)
            assertEquals(HttpStatusCode.BadRequest, posException.httpStatus)
        }
}
