package org.example.project.features.auth

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.insertEmployee
import org.example.project.features.auth.data.repository.RefreshTokenRepositoryImpl
import org.example.project.features.auth.domain.repository.RefreshTokenRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Behaviour [RefreshTokenRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the platform schema per test through [newEngine]. The `employees` row a token
 * references is seeded by raw SQL ([insertEmployee]); every call runs inside the engine's own write transaction.
 */
abstract class RefreshTokenRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: RefreshTokenRepository

    private val issued = LocalDateTime(2026, 11, 4, 8, 0, 0)
    private val expires = LocalDateTime(2026, 12, 4, 8, 0, 0)
    private val later = LocalDateTime(2026, 11, 4, 9, 30, 15)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = RefreshTokenRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun seedEmployee(): String {
        val id = UUID.randomUUID()
        write { insertEmployee(engine.driver, id, "u-$id", "n-${id.toString().take(8)}") }
        return id.toString()
    }

    private fun insert(
        jti: String,
        employeeId: String,
        expiresAt: LocalDateTime = expires,
    ) = write { repository.insert(jti, "hash-$jti", employeeId, "dev-A", issued, expiresAt) }

    private fun find(jti: String) = write { repository.findByJti(jti) }

    @Test
    fun `insert then findByJti returns every field`() {
        val employee = seedEmployee()
        insert("jti-1", employee)

        val row = assertNotNull(find("jti-1"))
        assertEquals("jti-1", row.jti)
        assertEquals("hash-jti-1", row.tokenHash)
        assertEquals(employee, row.employeeId)
        assertEquals("dev-A", row.deviceId)
        assertEquals(issued, row.issuedAt)
        assertEquals(expires, row.expiresAt)
        assertNull(row.revokedAt)
        assertNull(row.replacedByJti)
    }

    @Test
    fun `findByJti of an unknown jti is null`() {
        assertNull(find("nope"))
    }

    @Test
    fun `a second insert with the same jti is a unique violation`() {
        val employee = seedEmployee()
        insert("jti-1", employee)

        val failure = assertFailsWith<Throwable> { insert("jti-1", employee) }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `an insert for an unknown employee is a foreign key violation`() {
        val failure = assertFailsWith<Throwable> { insert("jti-1", UUID.randomUUID().toString()) }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `markRevoked with a successor sets revokedAt and replacedByJti on that jti only`() {
        val employee = seedEmployee()
        insert("jti-1", employee)
        insert("jti-2", employee)

        write { repository.markRevoked("jti-1", replacedByJti = "jti-2", now = later) }

        val revoked = assertNotNull(find("jti-1"))
        assertEquals(later, revoked.revokedAt)
        assertEquals("jti-2", revoked.replacedByJti)
        val other = assertNotNull(find("jti-2"))
        assertNull(other.revokedAt)
        assertNull(other.replacedByJti)
    }

    @Test
    fun `markRevoked without a successor keeps the existing replacedByJti`() {
        val employee = seedEmployee()
        insert("jti-1", employee)
        write { repository.markRevoked("jti-1", replacedByJti = "jti-2", now = issued) }

        write { repository.markRevoked("jti-1", replacedByJti = null, now = later) }

        val row = assertNotNull(find("jti-1"))
        assertEquals(later, row.revokedAt)
        assertEquals("jti-2", row.replacedByJti)
    }

    @Test
    fun `markRevoked without a successor on a fresh token leaves replacedByJti null`() {
        val employee = seedEmployee()
        insert("jti-1", employee)

        write { repository.markRevoked("jti-1", replacedByJti = null, now = later) }

        val row = assertNotNull(find("jti-1"))
        assertEquals(later, row.revokedAt)
        assertNull(row.replacedByJti)
    }

    @Test
    fun `revokeAllForEmployee revokes only that employee's live tokens and counts them`() {
        val alice = seedEmployee()
        val bob = seedEmployee()
        insert("a-1", alice)
        insert("a-2", alice)
        insert("a-old", alice)
        insert("b-1", bob)
        write { repository.markRevoked("a-old", replacedByJti = null, now = issued) }

        val count = write { repository.revokeAllForEmployee(alice, later) }

        assertEquals(2, count)
        assertEquals(later, find("a-1")?.revokedAt)
        assertEquals(later, find("a-2")?.revokedAt)
        assertEquals(issued, find("a-old")?.revokedAt, "an already revoked token keeps its stamp")
        assertNull(find("b-1")?.revokedAt)
    }

    @Test
    fun `revokeAllForEmployee with nothing live returns zero`() {
        val employee = seedEmployee()
        assertEquals(0, write { repository.revokeAllForEmployee(employee, later) })
    }

    @Test
    fun `deleteExpired deletes tokens expired before now and keeps one expiring exactly at now`() {
        val employee = seedEmployee()
        insert("past", employee, expiresAt = LocalDateTime(2026, 11, 4, 9, 59, 59))
        insert("exact", employee, expiresAt = LocalDateTime(2026, 11, 4, 10, 0, 0))
        insert("future", employee, expiresAt = LocalDateTime(2026, 11, 4, 10, 0, 1))

        val deleted = write { repository.deleteExpired(LocalDateTime(2026, 11, 4, 10, 0, 0)) }

        assertEquals(1, deleted)
        assertNull(find("past"))
        assertNotNull(find("exact"))
        assertNotNull(find("future"))
    }
}
