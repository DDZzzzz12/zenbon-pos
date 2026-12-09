package org.example.project.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.error.PosErrorCode
import org.example.project.features.order.domain.service.RotationAssignmentService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.terminalDeviceEmployee
import org.example.project.testutils.seed.platform.withRoundRobinAssignment
import org.example.project.testutils.seed.services.flagInPoolOnRow
import org.example.project.testutils.seed.services.poolEmployee
import org.example.project.testutils.seed.services.rotationAssignmentService
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** The round-robin rotation pick on TestDb. */
@Tag("testdb")
class RotationAssignmentServiceTest {
    private lateinit var db: TestDbScope
    private lateinit var service: RotationAssignmentService

    /** Binds this test's database and builds the rotation pick on it (the TestDb twin of the bridge-built field). */
    private fun on(scope: TestDbScope) {
        db = scope
        service = scope.rotationAssignmentService()
    }

    @Test
    fun `picks first employee when cursor is null`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                db.poolEmployee("001")
                db.poolEmployee("002")
                runBlocking { ShopConfigurationManager.setOrderRotationCursor(null) }

                val picked = runBlocking { service.pickNextEmployee() }
                assertEquals("001", picked.employeeNumber)
            },
        ) { _, _ -> }
    }

    @Test
    fun `advances cursor and wraps`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                db.poolEmployee("001")
                db.poolEmployee("002")
                runBlocking { ShopConfigurationManager.setOrderRotationCursor(null) }

                val first = runBlocking { service.pickNextEmployee() }
                val second = runBlocking { service.pickNextEmployee() }
                val third = runBlocking { service.pickNextEmployee() }

                assertEquals("001", first.employeeNumber)
                assertEquals("002", second.employeeNumber)
                assertEquals("001", third.employeeNumber)
            },
        ) { _, _ -> }
    }

    @Test
    fun `skips employees not in pool`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                db.poolEmployee("001", inPool = false)
                db.poolEmployee("002", inPool = true)
                runBlocking { ShopConfigurationManager.setOrderRotationCursor(null) }

                val picked = runBlocking { service.pickNextEmployee() }
                assertEquals("002", picked.employeeNumber)
            },
        ) { _, _ -> }
    }

    @Test
    fun `skips inactive employees`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                db.poolEmployee("001", inPool = true, active = false)
                db.poolEmployee("002", inPool = true)
                runBlocking { ShopConfigurationManager.setOrderRotationCursor(null) }

                val picked = runBlocking { service.pickNextEmployee() }
                assertEquals("002", picked.employeeNumber)
            },
        ) { _, _ -> }
    }

    @Test
    fun `throws when pool is empty`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                db.poolEmployee("001", inPool = false)
                runBlocking { ShopConfigurationManager.setOrderRotationCursor(null) }

                val ex =
                    assertThrows(PosException::class.java) {
                        runBlocking { service.pickNextEmployee() }
                    }
                assertEquals(PosErrorCode.ROTATION_POOL_EMPTY, ex.code)
                assertEquals(HttpStatusCode.Conflict, ex.httpStatus)
            },
        ) { _, _ -> }
    }

    @Test
    fun `a terminal-role employee flagged in the pool is never picked`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
            },
        ) { _, _ ->
            db.poolEmployee("001")
            // Flagged directly on the row, bypassing EmployeeServiceImpl.setRotationPool (which refuses
            // it): the pool query itself must never deal a table to a terminal account.
            val terminal = db.seed.terminalDeviceEmployee()
            db.flagInPoolOnRow(terminal.id)
            ShopConfigurationManager.setOrderRotationCursor(null)

            val first = service.pickNextEmployee()
            val second = service.pickNextEmployee()

            assertEquals("001", first.employeeNumber)
            assertEquals("001", second.employeeNumber, "the rotation wrapped onto the terminal account")
        }
    }

    @Test
    fun `throws ROTATION_POOL_EMPTY when the only flagged employee is the terminal device`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
            },
        ) { _, _ ->
            val terminal = db.seed.terminalDeviceEmployee()
            // Flagged directly on the row, bypassing EmployeeServiceImpl.setRotationPool (which refuses
            // it) — same as the "never picked" test above: the pool is then effectively empty of anyone
            // pickable, and the error detail must not claim otherwise.
            db.flagInPoolOnRow(terminal.id)
            ShopConfigurationManager.setOrderRotationCursor(null)

            db.seed.withRoundRobinAssignment(true) {
                val ex = assertFailsWith<PosException> { service.pickNextEmployee() }
                assertEquals(PosErrorCode.ROTATION_POOL_EMPTY, ex.code)
                assertEquals(HttpStatusCode.Conflict, ex.httpStatus)
            }
        }
    }

    @Test
    fun `a pick whose transaction rolls back leaves the cursor where the database has it`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
            },
        ) { _, _ ->
            // T9-18 / checklist 8.5: the order path picks inside its own transaction and then refuses
            // (409 TRAINING_MODE_MISMATCH). The DB cursor rolled back, but the config cache kept the
            // advance, so the next table skipped the waiter who was due. The order path's shape on TestDb:
            // `pickInTransaction` inside the caller's write transaction, which then throws and rolls back.
            db.poolEmployee("001")
            db.poolEmployee("002")
            ShopConfigurationManager.setOrderRotationCursor(null)
            val first = service.pickNextEmployee()
            assertEquals("001", first.employeeNumber)

            val refused =
                runCatching {
                    db.engine.transactor.run(write = true) {
                        assertEquals("002", service.pickInTransaction().employeeNumber)
                        throw PosException(PosErrorCode.TRAINING_MODE_MISMATCH, HttpStatusCode.Conflict, "refused after the pick")
                    }
                }.exceptionOrNull()
            assertIs<PosException>(refused)

            assertEquals(first.id, ShopConfigurationManager.getOrderRotationCursor()?.toString(), "the cursor kept a rolled-back pick")
            assertEquals("002", service.pickNextEmployee().employeeNumber, "the waiter who was due was skipped")
        }
    }
}
