package org.example.project.infrastructure.security

import org.example.project.core.auth.CapabilityBundles
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.testutils.seed.BootDefaults
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `BootSeeds`'s group seeding must converge on the definitions, not merely add to them.
 *
 * The seeding was `insertIgnore`-only, so it applied every capability the migrations ADD and none of
 * the ones they REMOVE. V111 deletes `REPORT_READ` and `DOCUMENT_READ` from `TERMINAL_DEVICE` to
 * close defect D4; against a database that already held those rows — a developer's persisted
 * `.dev-data` H2 — the seeding left them in place, so the environment silently kept the exposure the
 * release had closed.
 *
 * `SeededGroupsMatchBundlesTest` could not catch this. Every test gets a fresh database (on H2 an
 * `h2:mem:test_<nanoTime>`, on TestDb a copy of the template), so "rows already exist and disagree" never occurs there;
 * a test that only ever sees a clean database cannot tell insert-only from reconciling. This class
 * creates the disagreement on purpose and then re-seeds.
 *
 * On TestDb (step 5): the disagreeing rows are written with the row builder, and a re-seed is [BootDefaults.seed],
 * the production boot seed steps in boot's order on the test engine (the H2 class ran `bootstrapInitialData`, which
 * needs the H2 `DatabaseFactory`; its extra steps — release notes and the legacy backfills — touch no group).
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("BootSeeds reconciles permission groups")
class BootSeedsReconcilesGroupsTest {
    private lateinit var db: TestDbScope

    @BeforeAll
    fun setUp() {
        db = TestDbScope.open()
    }

    @AfterAll
    fun tearDown() {
        db.close()
    }

    private fun groupId(code: String): Long = db.sql.long("SELECT id FROM permission_group WHERE code = ?", code)

    private fun capabilitiesOf(code: String): Set<String> =
        db.sql
            .strings("SELECT capability FROM permission_group_capability WHERE group_id = ?", groupId(code))
            .filterNotNull()
            .toSet()

    /**
     * Re-runs the boot seeding, which is what a server start does. Deliberately the whole seed sequence
     * rather than the one group step: the defect was in how bootstrap behaves against a database that
     * already has rows, so testing anything smaller would test a different function.
     */
    private fun reseed() = BootDefaults.seed(db.engine)

    @Test
    fun `a capability the definitions no longer confer is removed on the next seed`() {
        // Exactly the D4 shape: put REPORT_READ back into TERMINAL_DEVICE the way a pre-Stage-2b
        // database would still have it.
        val id = groupId(EmployeeRole.TERMINAL_DEVICE.name)
        db.seed.rows.delete("permission_group_capability", mapOf("group_id" to id, "capability" to Capability.REPORT_READ.name))
        db.seed.rows.insert("permission_group_capability", "group_id" to id, "capability" to Capability.REPORT_READ.name)
        assertTrue(Capability.REPORT_READ.name in capabilitiesOf(EmployeeRole.TERMINAL_DEVICE.name))

        reseed()

        assertFalse(
            Capability.REPORT_READ.name in capabilitiesOf(EmployeeRole.TERMINAL_DEVICE.name),
            "seeding must REMOVE a capability the definitions dropped, not just add missing ones",
        )
    }

    @Test
    fun `a capability missing from the database is restored on the next seed`() {
        val id = groupId(EmployeeRole.TERMINAL_DEVICE.name)
        db.seed.rows.delete("permission_group_capability", mapOf("group_id" to id, "capability" to Capability.ORDER_WRITE.name))
        assertFalse(Capability.ORDER_WRITE.name in capabilitiesOf(EmployeeRole.TERMINAL_DEVICE.name))

        reseed()

        assertTrue(Capability.ORDER_WRITE.name in capabilitiesOf(EmployeeRole.TERMINAL_DEVICE.name))
    }

    @Test
    fun `a renamed group does not keep its old label`() {
        val id = groupId("ACCOUNTANT")
        db.seed.rows.update("permission_group", mapOf("name" to "Stale Name", "description" to "stale description"), mapOf("id" to id))

        reseed()

        val definition = CapabilityBundles.definitions().first { it.code == "ACCOUNTANT" }
        val row =
            db.sql
                .rows("SELECT name, description FROM permission_group WHERE id = ?", id)
                .single()
                .let { it["name"] as String to it["description"] as String? }
        assertEquals(definition.name to definition.description, row)
    }

    @Test
    fun `every group converges on its definition after a mutated re-seed`() {
        reseed()
        CapabilityBundles.definitions().forEach { definition ->
            assertEquals(
                definition.capabilities.map { it.name }.toSet(),
                capabilitiesOf(definition.code),
                "${definition.code} did not converge on its definition",
            )
        }
    }

    @Test
    fun `seeding is idempotent`() {
        reseed()
        val before = CapabilityBundles.definitions().associate { it.code to capabilitiesOf(it.code) }
        reseed()
        val after = CapabilityBundles.definitions().associate { it.code to capabilitiesOf(it.code) }
        assertEquals(before, after)
    }
}
