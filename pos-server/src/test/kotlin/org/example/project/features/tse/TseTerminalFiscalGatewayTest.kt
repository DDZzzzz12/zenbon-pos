package org.example.project.features.tse

import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.billRow
import org.example.project.testutils.seed.fiscal.fiscal
import org.example.project.testutils.seed.fiscal.orderRow
import org.example.project.testutils.seed.fiscal.sessionOwner
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `TseTerminalFiscalGateway.hasPendingSigning` reads the ecr signing state through `BillRepository` and
 * `OrderRepository`, inside the caller's transaction: a PENDING bill OR order of the terminal blocks, a
 * PENDING row of another terminal does not.
 */
@Tag("testdb")
@DisplayName("TseTerminalFiscalGateway.hasPendingSigning")
class TseTerminalFiscalGatewayTest {
    private lateinit var db: TestDbScope

    /** The pending check never asks the device. */
    private val noDevice: TseAdminProvider =
        Proxy.newProxyInstance(TseAdminProvider::class.java.classLoader, arrayOf(TseAdminProvider::class.java)) { _, method, _ ->
            throw UnsupportedOperationException("TseAdminProvider.${method.name} is not used here")
        } as TseAdminProvider

    private val gateway by lazy { db.fiscal.terminalFiscalGateway(noDevice) }

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() = db.close()

    private fun terminal(): Long =
        db.seed.write {
            db.fiscal
                .terminalRepository()
                .createUnbound("Till", "CASHIER", true)
                .id
        }

    private fun seedBill(
        terminalId: Long,
        status: TseSigningStatus,
    ) {
        val session = db.seed.tableWithSession(tableNumber = "GWB$terminalId")
        db.seed.billRow(
            employeeId = db.seed.sessionOwner(session.sessionId),
            sessionId = session.sessionId,
            billNumber = "GW-BILL-$terminalId",
            billAmount = "10.00",
            startTime = currentTimeStamp(),
            terminalId = terminalId,
            status = status,
        )
    }

    private fun seedOrder(
        terminalId: Long,
        status: TseSigningStatus,
    ) {
        val session = db.seed.tableWithSession(tableNumber = "GWO$terminalId")
        db.seed.orderRow(
            orderNumber = "GW-ORDER-$terminalId",
            employeeId = db.seed.sessionOwner(session.sessionId),
            sessionId = session.sessionId,
            orderTime = currentTimeStamp(),
            orderTotal = "10.00",
            orderStatus = OrderStatus.CONFIRMED.name,
            status = status,
            extra = listOf("terminal_id" to terminalId),
        )
    }

    @Test
    fun `a PENDING order alone blocks, a PENDING bill on another terminal does not`() {
        val withOrder = terminal()
        val withBill = terminal()
        val clean = terminal()
        seedOrder(withOrder, TseSigningStatus.PENDING)
        seedBill(withBill, TseSigningStatus.PENDING)
        seedBill(clean, TseSigningStatus.SIGNED)

        assertTrue(db.seed.write { gateway.hasPendingSigning(withOrder) }, "a PENDING order alone blocks")
        assertTrue(db.seed.write { gateway.hasPendingSigning(withBill) }, "a PENDING bill blocks its own terminal")
        assertFalse(db.seed.write { gateway.hasPendingSigning(clean) }, "another terminal's PENDING bill does not block this one")
    }
}
