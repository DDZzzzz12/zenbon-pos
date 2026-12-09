package org.example.project.features.employee

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.insertEmployee
import org.example.project.features.employee.data.repository.PermissionGroupRepositoryImpl
import org.example.project.features.employee.domain.repository.PermissionGroupRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [PermissionGroupRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the platform schema per test through [newEngine]. Employees ([insertEmployee]) and the
 * employee-to-group links are seeded by raw SQL; every call runs inside the engine's own write transaction.
 */
abstract class PermissionGroupRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: PermissionGroupRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = PermissionGroupRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun exec(sql: String) = write { engine.driver.execute(null, sql, 0) }

    private fun seedEmployee(status: String = "ACTIVE"): UUID {
        val id = UUID.randomUUID()
        write { insertEmployee(engine.driver, id, "u-$id", "n-${id.toString().take(8)}") }
        if (status != "ACTIVE") exec("UPDATE employees SET employment_status = '$status' WHERE employee_id = '$id'")
        return id
    }

    private fun link(
        employeeId: UUID,
        code: String,
    ) = exec(
        "INSERT INTO employee_permission_group (employee_id, group_id) " +
            "SELECT '$employeeId', permission_group.id FROM permission_group WHERE permission_group.code = '$code'",
    )

    private fun create(
        code: String,
        capabilities: Set<Capability> = emptySet(),
        name: String = "Name $code",
        description: String? = "Description $code",
    ) = write { repository.createGroup(code, name, description, capabilities) }

    private fun updatedAtOf(code: String): String =
        write {
            engine.driver
                .executeQuery(
                    null,
                    "SELECT CAST(updated_at AS TEXT) FROM permission_group WHERE code = '$code'",
                    { cursor ->
                        cursor.next()
                        QueryResult.Value(cursor.getString(0)!!)
                    },
                    0,
                ).value
        }

    private fun setUpdatedAt(code: String) = exec("UPDATE permission_group SET updated_at = '2020-01-01 00:00:00' WHERE code = '$code'")

    // --- create and read ---

    @Test
    fun `createGroup then findGroup returns every field of an operator group`() {
        assertTrue(create("BAR", setOf(Capability.ORDER_WRITE, Capability.ORDER_READ), "Bar", "Bar staff"))

        val group = assertNotNull(write { repository.findGroup("BAR") })
        assertEquals("BAR", group.code)
        assertEquals("Bar", group.name)
        assertEquals("Bar staff", group.description)
        assertFalse(group.isSystem)
        assertTrue(group.isDeletable)
        assertEquals(setOf(Capability.ORDER_WRITE, Capability.ORDER_READ), group.capabilities)
        assertEquals(0, group.memberCount)
    }

    @Test
    fun `a null description is stored as null`() {
        create("BAR", description = null)

        assertNull(write { repository.findGroup("BAR") }!!.description)
    }

    @Test
    fun `createGroup with a taken code returns false and changes nothing`() {
        create("BAR", setOf(Capability.ORDER_READ), name = "First")

        assertFalse(create("BAR", setOf(Capability.SYSTEM_CONFIG), name = "Second"))

        val group = write { repository.findGroup("BAR") }!!
        assertEquals("First", group.name)
        assertEquals(setOf(Capability.ORDER_READ), group.capabilities)
    }

    @Test
    fun `findGroup of an unknown code is null`() {
        assertNull(write { repository.findGroup("NOPE") })
    }

    @Test
    fun `listGroups is ordered by id and carries capabilities and member counts`() {
        create("ZULU", setOf(Capability.ORDER_READ))
        create("ALPHA")
        create("MIKE", setOf(Capability.SYSTEM_CONFIG, Capability.PERMISSION_ADMIN))
        link(seedEmployee(), "MIKE")

        val groups = write { repository.listGroups() }

        assertEquals(listOf("ZULU", "ALPHA", "MIKE"), groups.map { it.code })
        val expected = listOf(setOf(Capability.ORDER_READ), emptySet(), setOf(Capability.SYSTEM_CONFIG, Capability.PERMISSION_ADMIN))
        assertEquals(expected, groups.map { it.capabilities })
        assertEquals(listOf(0, 0, 1), groups.map { it.memberCount })
    }

    // --- updates ---

    @Test
    fun `updateGroupMetadata with a null name changes only the description and touches updated_at`() {
        create("BAR", name = "Bar", description = "old")
        setUpdatedAt("BAR")
        val before = updatedAtOf("BAR")

        assertTrue(write { repository.updateGroupMetadata("BAR", null, "d") })

        val group = write { repository.findGroup("BAR") }!!
        assertEquals("Bar", group.name)
        assertEquals("d", group.description)
        assertNotEquals(before, updatedAtOf("BAR"))
    }

    @Test
    fun `updateGroupMetadata with a null description changes only the name`() {
        create("BAR", name = "Bar", description = "keep")

        assertTrue(write { repository.updateGroupMetadata("BAR", "Tap", null) })

        val group = write { repository.findGroup("BAR") }!!
        assertEquals("Tap", group.name)
        assertEquals("keep", group.description)
    }

    @Test
    fun `replaceCapabilities sets exactly the new set and touches updated_at`() {
        create("BAR", setOf(Capability.ORDER_READ, Capability.ORDER_WRITE))
        setUpdatedAt("BAR")
        val before = updatedAtOf("BAR")

        assertTrue(write { repository.replaceCapabilities("BAR", setOf(Capability.ORDER_WRITE, Capability.SYSTEM_CONFIG)) })

        assertEquals(setOf(Capability.ORDER_WRITE, Capability.SYSTEM_CONFIG), write { repository.findGroup("BAR") }!!.capabilities)
        assertNotEquals(before, updatedAtOf("BAR"))

        assertTrue(write { repository.replaceCapabilities("BAR", emptySet()) })
        assertEquals(emptySet(), write { repository.findGroup("BAR") }!!.capabilities)
    }

    @Test
    fun `unknown codes return false or zero`() {
        assertFalse(write { repository.updateGroupMetadata("NOPE", "x", "y") })
        assertFalse(write { repository.replaceCapabilities("NOPE", setOf(Capability.ORDER_READ)) })
        assertFalse(write { repository.deleteGroup("NOPE") })
        assertEquals(0, write { repository.memberCount("NOPE") })
        assertNull(write { repository.findGroup("NOPE") })
    }

    // --- counts ---

    @Test
    fun `memberCount counts every member and activeHolderCount only the active ones`() {
        create("ADMINS", setOf(Capability.PERMISSION_ADMIN))
        create("OTHER", setOf(Capability.ORDER_READ))
        link(seedEmployee("ACTIVE"), "ADMINS")
        link(seedEmployee("INACTIVE"), "ADMINS")
        link(seedEmployee("ACTIVE"), "OTHER")

        assertEquals(2, write { repository.memberCount("ADMINS") })
        assertEquals(1, write { repository.activeHolderCount(Capability.PERMISSION_ADMIN) })
        assertEquals(1, write { repository.activeHolderCount(Capability.ORDER_READ) })
        assertEquals(0, write { repository.activeHolderCount(Capability.SYSTEM_CONFIG) })
    }

    @Test
    fun `activeHolderCount sums the active members of every group conferring the capability`() {
        create("A", setOf(Capability.SYSTEM_CONFIG))
        create("B", setOf(Capability.SYSTEM_CONFIG, Capability.ORDER_READ))
        link(seedEmployee(), "A")
        link(seedEmployee(), "B")

        assertEquals(2, write { repository.activeHolderCount(Capability.SYSTEM_CONFIG) })
    }

    // --- delete ---

    @Test
    fun `deleting a group with a member is a foreign key violation`() {
        create("BAR", setOf(Capability.ORDER_READ))
        link(seedEmployee(), "BAR")

        val failure = assertFailsWith<Throwable> { write { repository.deleteGroup("BAR") } }

        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
        assertNotNull(write { repository.findGroup("BAR") })
    }

    @Test
    fun `deleteGroup without members removes the group and its capabilities`() {
        create("BAR", setOf(Capability.ORDER_READ))

        assertTrue(write { repository.deleteGroup("BAR") })

        assertNull(write { repository.findGroup("BAR") })
        assertNull(write { repository.capabilitiesOfCode("BAR") })
        // The capability rows went with it: a new group under the same code starts empty.
        create("BAR")
        assertEquals(emptySet(), write { repository.findGroup("BAR") }!!.capabilities)
    }

    // --- lookups ---

    @Test
    fun `groupCodesOf maps only the assigned employees`() {
        create("A")
        create("B")
        val a = seedEmployee()
        val b = seedEmployee()
        val unassigned = seedEmployee()
        link(a, "A")
        link(b, "B")

        assertEquals(mapOf(a to "A", b to "B"), write { repository.groupCodesOf(listOf(a, b, unassigned)) })
        assertEquals(emptyMap(), write { repository.groupCodesOf(emptyList()) })
    }

    @Test
    fun `assignmentOf returns the group and its capabilities, or null when unassigned`() {
        create("BAR", setOf(Capability.ORDER_READ, Capability.ORDER_WRITE))
        val assigned = seedEmployee()
        link(assigned, "BAR")
        val unassigned = seedEmployee()

        assertEquals(
            PermissionGroupRepository.GroupAssignment("BAR", setOf(Capability.ORDER_READ, Capability.ORDER_WRITE)),
            write { repository.assignmentOf(assigned) },
        )
        assertNull(write { repository.assignmentOf(unassigned) })
        assertNull(write { repository.assignmentOf(UUID.randomUUID()) })
    }

    @Test
    fun `capabilitiesOfCode returns the set for a known code and null for an unknown one`() {
        create("BAR", setOf(Capability.ORDER_READ))
        create("EMPTY")

        assertEquals(setOf(Capability.ORDER_READ), write { repository.capabilitiesOfCode("BAR") })
        assertEquals(emptySet(), write { repository.capabilitiesOfCode("EMPTY") })
        assertNull(write { repository.capabilitiesOfCode("NOPE") })
    }

    @Test
    fun `an unknown capability string is dropped from every read`() {
        create("BAR", setOf(Capability.ORDER_READ))
        exec(
            "INSERT INTO permission_group_capability (group_id, capability) " +
                "SELECT permission_group.id, 'NOT_A_CAPABILITY' FROM permission_group WHERE permission_group.code = 'BAR'",
        )
        val employee = seedEmployee()
        link(employee, "BAR")

        assertEquals(setOf(Capability.ORDER_READ), write { repository.findGroup("BAR") }!!.capabilities)
        assertEquals(setOf(Capability.ORDER_READ), write { repository.listGroups() }.single().capabilities)
        assertEquals(setOf(Capability.ORDER_READ), write { repository.assignmentOf(employee) }!!.capabilities)
        assertEquals(setOf(Capability.ORDER_READ), write { repository.capabilitiesOfCode("BAR") })
    }

    // --- reconcile ---

    @Test
    fun `reconcileSystemGroup inserts a missing group as a system group`() {
        write { repository.reconcileSystemGroup("OWNER", "Owner", "Shop owner", setOf(Capability.SYSTEM_CONFIG, Capability.PERMISSION_ADMIN)) }

        val group = assertNotNull(write { repository.findGroup("OWNER") })
        assertEquals("Owner", group.name)
        assertEquals("Shop owner", group.description)
        assertTrue(group.isSystem)
        assertFalse(group.isDeletable)
        assertEquals(setOf(Capability.SYSTEM_CONFIG, Capability.PERMISSION_ADMIN), group.capabilities)
    }

    @Test
    fun `reconcileSystemGroup converges drifted metadata and capabilities`() {
        write { repository.reconcileSystemGroup("OWNER", "Owner", "Shop owner", setOf(Capability.SYSTEM_CONFIG, Capability.ORDER_READ)) }
        exec("UPDATE permission_group SET name = 'Stale', description = NULL WHERE code = 'OWNER'")
        exec(
            "INSERT INTO permission_group_capability (group_id, capability) " +
                "SELECT permission_group.id, 'NOT_A_CAPABILITY' FROM permission_group WHERE permission_group.code = 'OWNER'",
        )
        setUpdatedAt("OWNER")
        val before = updatedAtOf("OWNER")

        write { repository.reconcileSystemGroup("OWNER", "Owner", "Shop owner", setOf(Capability.ORDER_READ, Capability.PERMISSION_ADMIN)) }

        val group = write { repository.findGroup("OWNER") }!!
        assertEquals("Owner", group.name)
        assertEquals("Shop owner", group.description)
        assertEquals(setOf(Capability.ORDER_READ, Capability.PERMISSION_ADMIN), group.capabilities)
        assertNotEquals(before, updatedAtOf("OWNER"))
        // The unknown row is not wanted, so it is removed too: the capability rows equal the definition exactly.
        assertEquals(2L, capabilityRowCount("OWNER"))
    }

    @Test
    fun `reconcileSystemGroup run twice changes nothing the second time`() {
        val caps = setOf(Capability.SYSTEM_CONFIG, Capability.ORDER_READ)
        write { repository.reconcileSystemGroup("OWNER", "Owner", null, caps) }
        setUpdatedAt("OWNER")
        val before = updatedAtOf("OWNER")
        val group = write { repository.findGroup("OWNER") }

        write { repository.reconcileSystemGroup("OWNER", "Owner", null, caps) }

        assertEquals(before, updatedAtOf("OWNER"))
        assertEquals(group, write { repository.findGroup("OWNER") })
        assertEquals(2L, capabilityRowCount("OWNER"))
    }

    @Test
    fun `reconcileSystemGroup leaves other groups alone`() {
        create("BAR", setOf(Capability.ORDER_READ), name = "Bar")

        write { repository.reconcileSystemGroup("OWNER", "Owner", null, setOf(Capability.SYSTEM_CONFIG)) }

        val bar = write { repository.findGroup("BAR") }!!
        assertEquals("Bar", bar.name)
        assertEquals(setOf(Capability.ORDER_READ), bar.capabilities)
    }

    private fun capabilityRowCount(code: String): Long =
        write {
            engine.driver
                .executeQuery(
                    null,
                    "SELECT COUNT(*) FROM permission_group_capability JOIN permission_group ON permission_group.id = permission_group_capability.group_id " +
                        "WHERE permission_group.code = '$code'",
                    { cursor ->
                        cursor.next()
                        QueryResult.Value(cursor.getLong(0)!!)
                    },
                    0,
                ).value
        }
}
