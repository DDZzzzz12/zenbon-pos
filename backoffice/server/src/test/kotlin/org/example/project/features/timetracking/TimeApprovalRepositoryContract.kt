package org.example.project.features.timetracking

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.timetracking.ApprovalStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.timetracking.data.repository.TimeApprovalRepositoryImpl
import org.example.project.features.timetracking.domain.repository.TimeApprovalRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Behaviour [TimeApprovalRepositoryImpl] must show on every engine (see [TimeEntryRepositoryContract]). */
abstract class TimeApprovalRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: TimeApprovalRepository
    private lateinit var employee: UUID
    private lateinit var manager: UUID

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = TimeApprovalRepositoryImpl(engine)
        employee = write { TimeTrackingStubRows.employee(engine) }
        manager = write { TimeTrackingStubRows.employee(engine) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    @Test
    fun `create then find by id and by period returns every field`() {
        val created = write { repository.create(employee, 2026, 3) }
        val found = assertNotNull(write { repository.findById(created.id) })

        assertEquals(created, found)
        assertEquals(employee, found.employeeId)
        assertEquals(2026, found.periodYear)
        assertEquals(3, found.periodMonth)
        assertEquals(ApprovalStatus.SUBMITTED, found.status)
        assertNull(found.approvedBy)
        assertNull(found.approvedAt)
        assertNull(found.rejectionReason)
        assertEquals(found, write { repository.findByEmployeeAndPeriod(employee, 2026, 3) })
        assertNull(write { repository.findByEmployeeAndPeriod(employee, 2026, 4) })
        assertNull(write { repository.findByEmployeeAndPeriod(manager, 2026, 3) })
        assertNull(write { repository.findById(UUID.randomUUID()) })
    }

    @Test
    fun `a second submission for the same period is a unique violation`() {
        write { repository.create(employee, 2026, 3) }

        val failure = assertFailsWith<Throwable> { write { repository.create(employee, 2026, 3) } }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `approving records the approver and the time`() {
        val created = write { repository.create(employee, 2026, 3) }

        val approved = assertNotNull(write { repository.updateStatus(created.id, ApprovalStatus.APPROVED, manager, null) })

        assertEquals(ApprovalStatus.APPROVED, approved.status)
        assertEquals(manager, approved.approvedBy)
        assertNotNull(approved.approvedAt)
        assertNull(approved.rejectionReason)
        assertEquals(approved, write { repository.findById(created.id) })
    }

    @Test
    fun `rejecting records only the reason`() {
        val created = write { repository.create(employee, 2026, 3) }

        val rejected = assertNotNull(write { repository.updateStatus(created.id, ApprovalStatus.REJECTED, manager, "Pause fehlt") })

        assertEquals(created.copy(status = ApprovalStatus.REJECTED, rejectionReason = "Pause fehlt"), rejected)
        val again = assertNotNull(write { repository.updateStatus(created.id, ApprovalStatus.SUBMITTED, null, null) })
        assertEquals("Pause fehlt", again.rejectionReason)
        assertNull(write { repository.updateStatus(UUID.randomUUID(), ApprovalStatus.APPROVED, manager, null) })
    }

    @Test
    fun `pending approvals are the submitted ones, by submission time`() {
        val third = UUID.randomUUID()
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        write {
            insert(third, 2026, 1, LocalDateTime(2026, 2, 3, 10, 0), "SUBMITTED")
            insert(first, 2026, 2, LocalDateTime(2026, 2, 1, 9, 30, 15), "SUBMITTED")
            insert(second, 2026, 3, LocalDateTime(2026, 2, 1, 10, 0), "SUBMITTED")
            insert(UUID.randomUUID(), 2026, 4, LocalDateTime(2026, 1, 1, 0, 0), "APPROVED")
        }

        assertEquals(listOf(first, second, third), write { repository.findPendingApprovals() }.map { it.id })
    }

    private fun insert(
        id: UUID,
        year: Int,
        month: Int,
        submittedAt: LocalDateTime,
        status: String,
    ) {
        engine.driver.execute(
            null,
            "INSERT INTO time_approval (id, employee_id, period_year, period_month, submitted_at, status) VALUES (?, ?, ?, ?, ?, ?)",
            6,
        ) {
            bindString(0, id.toString())
            bindString(1, employee.toString())
            bindLong(2, year.toLong())
            bindLong(3, month.toLong())
            bindString(4, LocalDateTimeTextAdapter.encode(submittedAt))
            bindString(5, status)
        }
    }
}
