package org.example.project.service

import kotlinx.coroutines.runBlocking
import org.example.project.features.order.domain.service.RotationAssignmentService
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.services.poolEmployee
import org.example.project.testutils.seed.services.rotationAssignmentService
import org.example.project.testutils.seed.services.setRotationPool
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** The rotation peek on TestDb. */
@Tag("testdb")
class RotationPeekTest {
    private lateinit var db: TestDbScope
    private lateinit var service: RotationAssignmentService

    /** Binds this test's database and builds the rotation pick on it (the TestDb twin of the bridge-built field). */
    private fun on(scope: TestDbScope) {
        db = scope
        service = scope.rotationAssignmentService()
    }

    @Test
    fun `peek returns first when cursor unset`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                db.poolEmployee("001")
                db.poolEmployee("002")
                runBlocking { db.seed.setRoundRobinAssignment(true) }

                val peeked = runBlocking { service.peekNext() }
                assertEquals("001", peeked?.employeeNumber)
                assertNull(peeked?.displayName, "no employee_info row -> no display name")
            },
        ) { _, _ -> }
    }

    @Test
    fun `peek does not advance cursor`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                db.poolEmployee("001")
                db.poolEmployee("002")
                runBlocking { db.seed.setRoundRobinAssignment(true) }

                val first = runBlocking { service.peekNext() }
                val again = runBlocking { service.peekNext() }
                assertEquals(first, again)

                val picked = runBlocking { service.pickNextEmployee() }
                assertEquals(first?.employeeNumber, picked.employeeNumber)

                val following = runBlocking { service.peekNext() }
                assertEquals("002", following?.employeeNumber)
            },
        ) { _, _ -> }
    }

    @Test
    fun `peek is null when toggle off`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                db.poolEmployee("001")
                runBlocking { db.seed.setRoundRobinAssignment(false) }

                assertNull(runBlocking { service.peekNext() })
            },
        ) { _, _ -> }
    }

    @Test
    fun `peek is null when pool empty`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                runBlocking { db.seed.setRoundRobinAssignment(true) }

                assertNull(runBlocking { service.peekNext() })
            },
        ) { _, _ -> }
    }

    @Test
    fun `peek restarts at first when cursor employee left pool`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                val a = db.poolEmployee("001")
                db.poolEmployee("002")
                db.poolEmployee("003")
                runBlocking { db.seed.setRoundRobinAssignment(true) }

                val picked = runBlocking { service.pickNextEmployee() }
                assertEquals("001", picked.employeeNumber)
                db.setRotationPool(a.id, inPool = false)

                assertEquals("002", runBlocking { service.peekNext() }?.employeeNumber)
            },
        ) { _, _ -> }
    }

    @Test
    fun `peek creates no cursor row`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                db.poolEmployee("001")
                runBlocking { db.seed.setRoundRobinAssignment(true) }
                db.seed.rows.delete("shop_configuration", mapOf("key" to ConfigKey.ORDER_ROTATION_CURSOR.key))

                assertEquals("001", runBlocking { service.peekNext() }?.employeeNumber)

                val rows = db.sql.long("SELECT COUNT(*) FROM shop_configuration WHERE key = ?", ConfigKey.ORDER_ROTATION_CURSOR.key)
                assertEquals(0L, rows, "peek must not create the cursor row")
            },
        ) { _, _ -> }
    }
}
