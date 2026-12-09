package org.example.project.features.timetracking

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.timetracking.TimeApprovalDto
import org.example.project.core.domain.dto.timetracking.TimeEntryDto
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.employee.data.repository.EmployeeInfoRepositoryImpl
import org.example.project.features.employee.data.repository.EmployeeRepositoryImpl
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.timetracking.data.repository.CostCenterRepositoryImpl
import org.example.project.features.timetracking.data.repository.TimeApprovalRepositoryImpl
import org.example.project.features.timetracking.data.repository.TimeBreakRepositoryImpl
import org.example.project.features.timetracking.data.repository.TimeEntryRepositoryImpl
import org.example.project.features.timetracking.data.repository.WageTypeRepositoryImpl
import org.example.project.features.timetracking.data.service.DatevExportServiceImpl
import org.example.project.features.timetracking.data.service.TimeApprovalServiceImpl
import org.example.project.features.timetracking.data.service.TimeTrackingServiceImpl
import org.example.project.features.timetracking.data.service.TimeValidationServiceImpl
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.setPin
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Characterization of the time-tracking services end to end (on TestDb since step 5; H2 over the Exposed bridge before), written
 * against the Exposed-entity implementation before it moved to `:platform-db` and kept unchanged across
 * that move: the routes are unmounted, so this is the only enabled coverage of the services.
 *
 * Pins Review Focus 1 (clock-out while on a break closes the break and counts it) and 2 (a second
 * clock-in is a 409 and leaves exactly one open entry). Times inside the live shift are moved into the
 * past with direct table updates, so break minutes are not all zero.
 */
@Tag("testdb")
class TimeTrackingFlowTest {
    private lateinit var db: TestDbScope
    private lateinit var employee: EmployeeRecord
    private lateinit var manager: EmployeeRecord
    private lateinit var costCenterId: UUID

    private val configManager =
        object : IShopConfigurationManager by ShopConfigurationManager {
            override fun getCachedSettingString(key: ConfigKey): String? = null

            override suspend fun getDatevXmlConsultantNumber(): String = "12345"

            override suspend fun getDatevXmlClientNumber(): String = "67890"
        }

    private lateinit var tracking: TimeTrackingServiceImpl
    private lateinit var approvals: TimeApprovalServiceImpl
    private lateinit var datev: DatevExportServiceImpl

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
        employee = db.seed.cashier(employeeNumber = "1001", username = "anna")
        manager = db.seed.manager(employeeNumber = "2001", username = "manager")
        db.seed.setPin(employee.id, PIN)
        costCenterId = db.seed.write { CostCenterRepositoryImpl(db.engine).create("KST1", "Kueche", true).id }
        buildServices()
    }

    @AfterEach
    fun tearDown() = db.close()

    private fun buildServices() {
        val engine = db.engine
        val tx = engine.transactor
        val auditor = OperationAuditor(tx, AuditWriteRepositoryImpl(engine), AuditActorLookupImpl(engine))
        val entries = TimeEntryRepositoryImpl(engine)
        val breaks = TimeBreakRepositoryImpl(engine)
        val costCenters = CostCenterRepositoryImpl(engine)
        val employees = EmployeeRepositoryImpl(engine)
        val validation = TimeValidationServiceImpl(entries, configManager)
        tracking =
            TimeTrackingServiceImpl(entries, breaks, employees, EmployeeInfoRepositoryImpl(engine), costCenters, validation, tx, auditor)
        approvals = TimeApprovalServiceImpl(TimeApprovalRepositoryImpl(engine), entries, breaks, employees, tx)
        datev =
            DatevExportServiceImpl(
                entries,
                breaks,
                WageTypeRepositoryImpl(engine),
                employees,
                costCenters,
                validation,
                configManager,
                tx,
            )
    }

    private val employeeId get() = employee.id.toString()

    @Test
    fun `the live shift, manual entries and the month approval behave as today`() =
        runBlocking {
            liveShift()
            monthFlow()
        }

    private suspend fun liveShift() {
        val shift = tracking.clockIn(TimeEntryDto.ClockInRequestDto(NUMBER, PIN, costCenterId.toString(), "Frueh"))
        val entryId = UUID.fromString(shift.id)
        assertFalse(shift.isOnBreak)
        assertEquals("Kueche", shift.costCenterName)
        assertEquals("anna", shift.employeeName)
        assertEquals(NUMBER, shift.employeeNumber)
        val now = currentTimeStamp()
        moveClockIn(entryId, now.minusMinutes(120))

        val active = tracking.getActiveShifts(employeeId, seesEveryone = true)
        assertEquals(listOf(shift.id), active.map { it.id })

        val second = assertFailsWith<PosException> { tracking.clockIn(TimeEntryDto.ClockInRequestDto(NUMBER, PIN)) }
        assertEquals(HttpStatusCode.Conflict, second.httpStatus)
        assertEquals("Employee already has an active shift", second.message)
        assertEquals(1, tracking.getActiveShifts(employeeId, seesEveryone = true).size)

        val onBreak = tracking.startBreak(TimeEntryDto.BreakStartRequestDto(NUMBER, PIN))
        assertTrue(onBreak.isOnBreak)
        assertNotNull(onBreak.currentBreakStartedAt)
        val doubleBreak = assertFailsWith<PosException> { tracking.startBreak(TimeEntryDto.BreakStartRequestDto(NUMBER, PIN)) }
        assertEquals(HttpStatusCode.Conflict, doubleBreak.httpStatus)
        assertEquals("Break already in progress", doubleBreak.message)

        val backFromBreak = tracking.endBreak(TimeEntryDto.BreakEndRequestDto(NUMBER, PIN))
        assertFalse(backFromBreak.isOnBreak)
        assertNull(backFromBreak.currentBreakStartedAt)
        moveOnlyBreak(entryId, start = now.minusMinutes(60), end = now.minusMinutes(50))

        val noBreak = assertFailsWith<PosException> { tracking.endBreak(TimeEntryDto.BreakEndRequestDto(NUMBER, PIN)) }
        assertEquals(HttpStatusCode.NotFound, noBreak.httpStatus)

        tracking.startBreak(TimeEntryDto.BreakStartRequestDto(NUMBER, PIN))
        moveOpenBreakStart(entryId, now.minusMinutes(15))

        val wrongPin = assertFailsWith<PosException> { tracking.clockOut(TimeEntryDto.ClockOutRequestDto(NUMBER, "9999")) }
        assertEquals(HttpStatusCode.Unauthorized, wrongPin.httpStatus)

        val out = tracking.clockOut(TimeEntryDto.ClockOutRequestDto(NUMBER, PIN, "Feierabend"))
        assertNotNull(out.clockOut)
        assertEquals(2, out.breaks.size)
        assertTrue(out.breaks.all { it.breakEnd != null }, "clock-out must close the open break: ${out.breaks}")
        assertEquals(listOf(10, 15), out.breaks.map { it.durationMinutes }.sortedBy { it })
        assertEquals(25, out.totalBreakMinutes)
        assertEquals(95, out.netWorkMinutes)
        assertEquals("Feierabend", out.comment)
        assertEquals("KST1", out.costCenterCode)
        assertEquals("DRAFT", out.status)
        assertTrue(tracking.getActiveShifts(employeeId, seesEveryone = true).isEmpty())

        val auditRows =
            db.sql.strings("SELECT entity_type FROM transaction_audit_log WHERE operation = ?", "CLOCK_IN")
        // One success row and one failure row (the 409), both under TIME_ENTRY.
        assertEquals(listOf("TIME_ENTRY", "TIME_ENTRY"), auditRows)
    }

    private suspend fun monthFlow() {
        val manual =
            tracking.createManualEntry(
                TimeEntryDto.ManualEntryRequestDto(
                    employeeId = employeeId,
                    date = "2026-03-10",
                    startTime = "2026-03-10T08:00",
                    endTime = "2026-03-10T16:30",
                    breakMinutes = 30,
                    costCenterId = costCenterId.toString(),
                    comment = "Inventur",
                ),
                createdByEmployeeId = manager.id.toString(),
            )
        assertTrue(manual.manualEntry)
        assertEquals("2026-03-10T16:30", manual.clockOut)
        assertEquals(1, manual.breaks.size)
        assertEquals("2026-03-10T08:00", manual.breaks[0].breakStart)
        assertEquals("2026-03-10T08:30", manual.breaks[0].breakEnd)
        assertEquals(30, manual.breaks[0].durationMinutes)
        assertEquals(30, manual.totalBreakMinutes)
        assertEquals(480, manual.netWorkMinutes)
        assertEquals("DRAFT", manual.status)

        val edited = tracking.updateEntry(manual.id, TimeEntryDto.UpdateEntryRequestDto(comment = "Inventur korrigiert"))
        assertEquals("Inventur korrigiert", edited.comment)
        assertEquals(manual.clockIn, edited.clockIn)
        assertEquals(manual.clockOut, edited.clockOut)
        assertEquals(manual.costCenterId, edited.costCenterId)
        assertEquals(manual.breaks, edited.breaks)

        // Today's behaviour: time_break has no ON DELETE CASCADE, so deleting a DRAFT entry that has a
        // break is refused by the foreign key (a database exception, not a PosException) and the entry stays.
        val withBreak = manualEntry("2026-03-11", "08:00", "12:00", breakMinutes = 15)
        val refused = assertFailsWith<Exception> { tracking.deleteEntry(withBreak.id) }
        assertFalse(refused is PosException, "expected the FK refusal, got $refused")
        assertTrue(tracking.getMyEntries(employeeId, 2026, 3).any { it.id == withBreak.id })

        val withoutBreak = manualEntry("2026-03-12", "08:00", "12:00", breakMinutes = 0)
        tracking.deleteEntry(withoutBreak.id)
        assertFalse(tracking.getMyEntries(employeeId, 2026, 3).any { it.id == withoutBreak.id })

        val march = tracking.getMyEntries(employeeId, 2026, 3)
        assertEquals(listOf("2026-03-10", "2026-03-11"), march.map { it.date })

        val overview = tracking.getMonthlyOverview(employeeId, 2026, 3)
        assertEquals(480 + 225, overview.actualWorkMinutes)
        assertEquals(30 + 15, overview.totalBreakMinutes)
        assertEquals(2, overview.workingDays)
        assertEquals("DRAFT", overview.status)

        val submitted = approvals.submitMonth(employeeId, TimeApprovalDto.SubmitRequestDto(2026, 3))
        assertEquals("SUBMITTED", submitted.status)
        assertEquals(1001, submitted.employeeNumber)
        assertEquals(480 + 225, submitted.totalWorkMinutes)
        assertTrue(tracking.getMyEntries(employeeId, 2026, 3).all { it.status == "SUBMITTED" })

        val again = assertFailsWith<PosException> { approvals.submitMonth(employeeId, TimeApprovalDto.SubmitRequestDto(2026, 3)) }
        assertEquals(HttpStatusCode.Conflict, again.httpStatus)

        val pending = approvals.getPendingApprovals()
        assertEquals(listOf(submitted.id), pending.map { it.id })
        assertEquals(2, pending[0].entryCount)
        assertEquals(480 + 225, pending[0].totalWorkMinutes)

        val approved = approvals.approveMonth(manager.id.toString(), TimeApprovalDto.ApproveRequestDto(submitted.id))
        assertEquals("APPROVED", approved.status)
        assertEquals("manager", approved.approvedByName)
        assertNotNull(approved.approvedAt)
        assertTrue(tracking.getMyEntries(employeeId, 2026, 3).all { it.status == "APPROVED" })
        assertTrue(approvals.getPendingApprovals().isEmpty())

        manualEntry("2026-04-02", "09:00", "13:00", breakMinutes = 0)
        val april = approvals.submitMonth(employeeId, TimeApprovalDto.SubmitRequestDto(2026, 4))
        val rejected = approvals.rejectMonth(manager.id.toString(), TimeApprovalDto.RejectRequestDto(april.id, "Pause fehlt"))
        assertEquals("REJECTED", rejected.status)
        assertEquals("Pause fehlt", rejected.rejectionReason)
        assertNull(rejected.approvedByName)
        assertNull(rejected.approvedAt)
        assertTrue(tracking.getMyEntries(employeeId, 2026, 4).all { it.status == "DRAFT" })
        assertEquals("REJECTED", approvals.getApprovalStatus(employeeId, 2026, 4).status)

        val approvedDelete = assertFailsWith<PosException> { tracking.deleteEntry(manual.id) }
        assertEquals(HttpStatusCode.Conflict, approvedDelete.httpStatus)
        assertEquals("Can only delete DRAFT entries", approvedDelete.message)

        val csv = datev.generateCsv(2026, 3).toString(Charsets.UTF_8)
        assertEquals(
            "12345;67890;03/2026\r\n" +
                "1001;10;;200;8,00;;;;;KST1;\r\n" +
                "1001;11;;200;3,75;;;;;;\r\n",
            csv,
        )
    }

    private suspend fun manualEntry(
        date: String,
        start: String,
        end: String,
        breakMinutes: Int,
    ) = tracking.createManualEntry(
        TimeEntryDto.ManualEntryRequestDto(
            employeeId = employeeId,
            date = date,
            startTime = "${date}T$start",
            endTime = "${date}T$end",
            breakMinutes = breakMinutes,
        ),
        createdByEmployeeId = manager.id.toString(),
    )

    private fun moveClockIn(
        entryId: UUID,
        at: LocalDateTime,
    ) = check(db.seed.rows.update("time_entry", mapOf("clock_in" to at), mapOf("id" to entryId)) == 1L)

    private fun moveOnlyBreak(
        entryId: UUID,
        start: LocalDateTime,
        end: LocalDateTime,
    ) = db.seed.rows.update("time_break", mapOf("break_start" to start, "break_end" to end), mapOf("time_entry_id" to entryId))

    private fun moveOpenBreakStart(
        entryId: UUID,
        start: LocalDateTime,
    ) {
        val open = db.sql.strings("SELECT id FROM time_break WHERE time_entry_id = ? AND break_end IS NULL", entryId).single()
        check(db.seed.rows.update("time_break", mapOf("break_start" to start), mapOf("id" to UUID.fromString(open))) == 1L)
    }

    private fun LocalDateTime.minusMinutes(minutes: Int): LocalDateTime = (toInstant(TimeZone.UTC) - minutes.minutes).toLocalDateTime(TimeZone.UTC)

    private companion object {
        const val NUMBER = "1001"
        const val PIN = "1234"
    }
}
