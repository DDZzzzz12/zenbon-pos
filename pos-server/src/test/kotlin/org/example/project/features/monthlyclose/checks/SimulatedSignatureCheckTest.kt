package org.example.project.features.monthlyclose.checks

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.monthlyclose.MonthlyCloseDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.monthlyclose.data.repository.SimulatedSignatureRepositoryImpl
import org.example.project.features.monthlyclose.data.service.checks.SimulatedSignatureCheck
import org.example.project.features.monthlyclose.domain.repository.SimulatedSignatureRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.billRow
import org.example.project.testutils.seed.fiscal.orderRow
import org.example.project.testutils.seed.fiscal.sessionOwner
import org.example.project.testutils.seed.fiscal.tseTransactionRow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * 2026-09-18 e2e finding #1: a NORMAL-configured shop without reachable hardware stored simulated
 * signatures as SIGNED. `no_simulated_signatures` must find those rows by the simulator's serial.
 * Runs `SimulatedSignature.sq` on TestDb over fixture rows the row builder wrote (the H2 version needed the app only
 * for its database).
 */
@Tag("testdb")
class SimulatedSignatureCheckTest {
    private val start = LocalDateTime.parse("2026-09-01T00:00:00")
    private val end = LocalDateTime.parse("2026-10-01T00:00:00")
    private val inWindow = LocalDateTime.parse("2026-09-18T12:00:00")

    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() = db.close()

    private fun seedBill(
        serial: String,
        status: TseSigningStatus,
    ) {
        val tws = db.seed.tableWithSession("SIMSIG")
        val txId = db.seed.tseTransactionRow(serial = serial, transactionNumber = 4711L, processType = "Kassenbeleg-V1", tseMode = TseMode.NORMAL)
        db.seed.billRow(
            employeeId = db.seed.sessionOwner(tws.sessionId),
            sessionId = tws.sessionId,
            billNumber = "SIMSIG-1",
            billAmount = "10.0000",
            tips = "0.0000",
            startTime = inWindow,
            status = status,
            tseTransactionId = txId,
        )
    }

    /** An order (Bestellung-V1) signed by the simulator — a live DB held 6 the first check missed. */
    private fun seedOrder(serial: String) {
        val tws = db.seed.tableWithSession("SIMORD")
        val txId = db.seed.tseTransactionRow(serial = serial, transactionNumber = 4712L, processType = "Bestellung-V1", tseMode = TseMode.NORMAL)
        db.seed.orderRow(
            orderNumber = "ORD-SIMSIG-1",
            employeeId = db.seed.sessionOwner(tws.sessionId),
            sessionId = tws.sessionId,
            orderTime = inWindow,
            orderTotal = "10.0000",
            status = TseSigningStatus.SIGNED,
            tseTransactionId = txId,
        )
    }

    private fun runCheck(): MonthlyCloseDto.ChecklistItemDto =
        db.seed.read { SimulatedSignatureCheck(SimulatedSignatureRepositoryImpl(db.engine)).run(start, end) }

    @Test
    fun `SIGNED bill with the simulated serial fails the check`() {
        seedBill(SimulatedSignatureRepository.SIMULATED_SERIAL, TseSigningStatus.SIGNED)
        val item = runCheck()
        assertEquals("no_simulated_signatures", item.id)
        assertEquals(MonthlyCloseDto.ChecklistStatus.FAILED, item.status)
        assertEquals(1, item.affectedCount)
    }

    /** The form a live database actually holds (2026-09-19): the serial persisted hex-encoded. */
    @Test
    fun `SIGNED bill with the hex-encoded simulated serial fails the check`() {
        seedBill("53494D2D5453452D303031", TseSigningStatus.SIGNED)
        assertEquals(MonthlyCloseDto.ChecklistStatus.FAILED, runCheck().status)
    }

    @Test
    fun `SIGNED bill with the plain simulated serial fails the check`() {
        seedBill("SIM-TSE-001", TseSigningStatus.SIGNED)
        assertEquals(MonthlyCloseDto.ChecklistStatus.FAILED, runCheck().status)
    }

    @Test
    fun `SIGNED order with the simulated serial fails the check`() {
        seedOrder("53494D2D5453452D303031")
        val item = runCheck()
        assertEquals(MonthlyCloseDto.ChecklistStatus.FAILED, item.status)
        assertEquals(1, item.affectedCount)
    }

    @Test
    fun `configured SIMULATION rows are not flagged`() {
        seedBill(SimulatedSignatureRepository.SIMULATED_SERIAL, TseSigningStatus.SIMULATION)
        assertEquals(MonthlyCloseDto.ChecklistStatus.PASSED, runCheck().status)
    }

    @Test
    fun `a real serial passes`() {
        seedBill("cmVhbC1zZXJpYWw=", TseSigningStatus.SIGNED)
        assertEquals(MonthlyCloseDto.ChecklistStatus.PASSED, runCheck().status)
    }
}
