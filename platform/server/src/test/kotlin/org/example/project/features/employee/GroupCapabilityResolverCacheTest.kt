package org.example.project.features.employee

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.features.employee.data.service.GroupCapabilityResolver
import org.example.project.features.employee.domain.repository.PermissionGroupRepository
import org.example.project.features.employee.domain.repository.PermissionGroupRepository.GroupAssignment
import org.example.project.features.employee.domain.repository.PermissionGroupRepository.GroupRecord
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@DisplayName("GroupCapabilityResolver caching and stale-put guard")
class GroupCapabilityResolverCacheTest {
    private object DirectTransactor : Transactor {
        override suspend fun <T> run(
            write: Boolean,
            isolation: Isolation,
            block: () -> T,
        ): T = block()

        override suspend fun <T> runIndependent(block: () -> T): T = block()

        override fun isInTransaction(): Boolean = false
    }

    /** Counts reads; optionally parks the first read of each kind on a latch after capturing its value. */
    private class FakeGroups : PermissionGroupRepository {
        val assignmentCalls = AtomicInteger()
        val codeCalls = AtomicInteger()

        @Volatile var assignment: GroupAssignment? = null

        @Volatile var codeCaps: Set<Capability>? = null

        @Volatile var assignmentGate: CountDownLatch? = null

        @Volatile var codeGate: CountDownLatch? = null
        val assignmentEntered = CountDownLatch(1)
        val codeEntered = CountDownLatch(1)

        override fun assignmentOf(employeeId: UUID): GroupAssignment? {
            assignmentCalls.incrementAndGet()
            val value = assignment
            assignmentGate?.let {
                assignmentEntered.countDown()
                it.await(5, TimeUnit.SECONDS)
            }
            return value
        }

        override fun capabilitiesOfCode(code: String): Set<Capability>? {
            codeCalls.incrementAndGet()
            val value = codeCaps
            codeGate?.let {
                codeEntered.countDown()
                it.await(5, TimeUnit.SECONDS)
            }
            return value
        }

        override fun listGroups(): List<GroupRecord> = TODO()

        override fun findGroup(code: String): GroupRecord? = TODO()

        override fun createGroup(
            code: String,
            name: String,
            description: String?,
            capabilities: Set<Capability>,
        ): Boolean = TODO()

        override fun updateGroupMetadata(
            code: String,
            name: String?,
            description: String?,
        ): Boolean = TODO()

        override fun replaceCapabilities(
            code: String,
            capabilities: Set<Capability>,
        ): Boolean = TODO()

        override fun deleteGroup(code: String): Boolean = TODO()

        override fun memberCount(code: String): Int = TODO()

        override fun groupCodesOf(employeeIds: Collection<UUID>): Map<UUID, String> = TODO()

        override fun activeHolderCount(capability: Capability): Int = TODO()

        override fun reconcileSystemGroup(
            code: String,
            name: String,
            description: String?,
            capabilities: Set<Capability>,
        ): Unit = TODO()
    }

    private val groups = FakeGroups()
    private val resolver = GroupCapabilityResolver(groups, DirectTransactor)
    private val id = UUID.randomUUID()
    private val old = setOf(Capability.ZBON_CLOSE)
    private val new = setOf(Capability.MONTHLY_CLOSE)

    @Test
    fun `an unassigned employee resolves to empty and the miss is cached`() =
        runBlocking {
            assertEquals(emptySet(), resolver.forEmployee(id))
            assertEquals(emptySet(), resolver.forEmployee(id))
            assertNull(resolver.groupCodeFor(id))
            assertEquals(1, groups.assignmentCalls.get())
        }

    @Test
    fun `an unknown group code returns null and is not cached`() =
        runBlocking {
            assertNull(resolver.forGroupCode("NOPE"))
            assertNull(resolver.forGroupCode("NOPE"))
            assertEquals(2, groups.codeCalls.get())
        }

    @Test
    fun `invalidate during an in-flight employee load keeps the stale value out of the cache`() =
        runBlocking {
            groups.assignment = GroupAssignment("G", old)
            groups.assignmentGate = CountDownLatch(1)
            val inFlight = async(Dispatchers.IO) { resolver.forEmployee(id) }
            assertTrue(groups.assignmentEntered.await(5, TimeUnit.SECONDS))

            groups.assignment = GroupAssignment("G", new)
            resolver.invalidate(id)
            groups.assignmentGate!!.countDown()

            assertEquals(old, inFlight.await())
            groups.assignmentGate = null
            assertEquals(new, resolver.forEmployee(id))
            assertEquals(2, groups.assignmentCalls.get())
        }

    @Test
    fun `invalidateAll during an in-flight group-code load keeps the stale value out of the cache`() =
        runBlocking {
            groups.codeCaps = old
            groups.codeGate = CountDownLatch(1)
            val inFlight = async(Dispatchers.IO) { resolver.forGroupCode("G") }
            assertTrue(groups.codeEntered.await(5, TimeUnit.SECONDS))

            groups.codeCaps = new
            resolver.invalidateAll()
            groups.codeGate!!.countDown()

            assertEquals(old, inFlight.await())
            groups.codeGate = null
            assertEquals(new, resolver.forGroupCode("G"))
            assertEquals(2, groups.codeCalls.get())
        }
}
