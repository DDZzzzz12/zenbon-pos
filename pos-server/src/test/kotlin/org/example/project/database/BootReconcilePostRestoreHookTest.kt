package org.example.project.database

import kotlinx.coroutines.runBlocking
import org.example.project.core.auth.CapabilityBundles
import org.example.project.features.employee.data.repository.PermissionGroupRepositoryImpl
import org.example.project.testutils.SqliteTestDbHandle
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("testdb")
class BootReconcilePostRestoreHookTest {
    @Test
    fun `a hook built on a SQLite engine reconciles that engine without DatabaseFactory`() {
        val handle = SqliteTestDbHandle.open()
        try {
            val groups = PermissionGroupRepositoryImpl(handle.engine)

            fun codes() = runBlocking { handle.engine.transactor.run { groups.listGroups().map { it.code } } }
            assertEquals(emptyList(), codes(), "a fresh installation has no system groups")

            runBlocking { BootReconcilePostRestoreHook { handle.engine }.afterRestoreCommitted() }

            val codes = codes()
            assertTrue(codes.isNotEmpty(), "the hook seeded no system group")
            assertEquals(CapabilityBundles.definitions().map { it.code }.toSet(), codes.toSet())
        } finally {
            handle.close()
        }
    }
}
