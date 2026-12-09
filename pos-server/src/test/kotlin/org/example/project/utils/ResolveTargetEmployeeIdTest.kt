package org.example.project.utils

import io.ktor.http.HttpStatusCode
import org.example.project.core.error.PosErrorCode
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * [resolveTargetEmployeeId] makes the scoping decision on ids with the checks, order and exceptions of the former
 * entity form `resolveTargetEmployee`. On TestDb (step 5 S4j) existence is answered by the production
 * `EmployeeRepository`; the entity-form leg is gone (no main code calls `resolveTargetEmployee`, which delegates to
 * this id form), and every expected code, status, message and target is unchanged.
 */
@Tag("testdb")
class ResolveTargetEmployeeIdTest {
    private lateinit var db: TestDbScope
    private lateinit var requester: UUID
    private lateinit var other: UUID

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
        requester = db.seed.cashier().id
        other = db.seed.manager().id
    }

    @AfterEach
    fun tearDown() = db.close()

    private fun byId(
        employeeId: String,
        filter: String?,
        seesEveryone: Boolean,
    ): UUID? {
        val employees = db.seed.repository<EmployeeRepository>()
        return db.seed.read { resolveTargetEmployeeId(employeeId, filter, seesEveryone) { employees.getEmployeeById(it) != null } }
    }

    /** The id form refuses with [code], [status] and [message]. */
    private fun assertRefused(
        code: PosErrorCode,
        status: HttpStatusCode,
        message: String,
        employeeId: String,
        filter: String? = null,
        seesEveryone: Boolean = false,
    ) {
        val e = assertFailsWith<PosException> { byId(employeeId, filter, seesEveryone) }
        assertEquals(code, e.code)
        assertEquals(status, e.httpStatus)
        assertEquals(message, e.message)
    }

    /** The id form chooses [expected]. */
    private fun assertTarget(
        expected: UUID?,
        employeeId: String,
        filter: String?,
        seesEveryone: Boolean,
    ) {
        assertEquals(expected, byId(employeeId, filter, seesEveryone), "id form")
    }

    @Test
    fun `a blank requester id is unauthorized`() = assertRefused(PosErrorCode.AUTH_INVALID_CREDENTIALS, HttpStatusCode.Unauthorized, "Missing employee id", " ")

    @Test
    fun `a malformed requester id is unauthorized`() =
        assertRefused(PosErrorCode.AUTH_INVALID_CREDENTIALS, HttpStatusCode.Unauthorized, "Invalid employee id", "not-a-uuid")

    @Test
    fun `an unknown requester is not found`() {
        val unknown = UUID.randomUUID()
        assertRefused(PosErrorCode.EMPLOYEE_NOT_FOUND, HttpStatusCode.NotFound, "Employee $unknown not found", unknown.toString())
    }

    /** The requester is checked before the filter: an unknown requester with a malformed filter is a 404. */
    @Test
    fun `the requester is checked before the filter`() {
        val unknown = UUID.randomUUID()
        assertRefused(
            PosErrorCode.EMPLOYEE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Employee $unknown not found",
            unknown.toString(),
            filter = "garbage",
            seesEveryone = true,
        )
    }

    @Test
    fun `seesEveryone with a filter targets the filtered employee`() = assertTarget(other, requester.toString(), other.toString(), true)

    @Test
    fun `seesEveryone with an unknown filter is not found`() {
        val unknown = UUID.randomUUID()
        assertRefused(
            PosErrorCode.EMPLOYEE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Employee $unknown not found",
            requester.toString(),
            filter = unknown.toString(),
            seesEveryone = true,
        )
    }

    @Test
    fun `seesEveryone with a malformed filter is a bad request`() =
        assertRefused(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            "employee_id must be a valid UUID",
            requester.toString(),
            filter = "garbage",
            seesEveryone = true,
        )

    @Test
    fun `seesEveryone alone means everyone`() {
        assertTarget(null, requester.toString(), null, true)
        assertNull(byId(requester.toString(), null, true))
    }

    @Test
    fun `otherwise the requester, whatever the filter says`() {
        assertTarget(requester, requester.toString(), null, false)
        assertTarget(requester, requester.toString(), other.toString(), false)
        assertTarget(requester, requester.toString(), "garbage", false)
        assertTarget(requester, requester.toString(), UUID.randomUUID().toString(), false)
    }
}
