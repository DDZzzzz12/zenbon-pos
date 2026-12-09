package org.example.project.features.bill

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.historicPayment
import org.example.project.testutils.seed.sales.zBon
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.uuid
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Round-3 KABS-1: DELETE /api/v1/bills/{id} (storno) must reject a bill whose business day is
 * already closed (zBon != null). Once the closing is
 * exported the bill's data is frozen; a storno would rewrite the closed closing's businesscases and
 * its cash refund would never reach the current closing's balance.
 *
 * On TestDb (step 5 S4e): the paid bill and the closing are rows of the row builder, as the entities were.
 */
@Tag("testdb")
@DisplayName("deleteBill closed-day guard (round-3 KABS-1)")
class BillDeleteClosedDayTest {
    // Device identity for the terminal-capability ceiling in RouteAuthorizationPlugin — every
    // DELETE /api/v1/bills/{id} call in this file logs in with this deviceId, matching the
    // fiscal+registered Terminal seeded by seedPaidCashBill.
    private val deviceId = "delete-closed-day-device"

    // BillNumberTracker is a JVM-global singleton that survives across tests; deleteBill reserves a
    // reverse-bill number and only releases it on the failure path. Clear after each test to keep
    // this class hermetic (see BillChangePaymentTest for the full rationale). @AfterEach only.
    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private data class Fixture(
        val billId: Long,
    )

    private var fixture: Fixture? = null
    private lateinit var db: TestDbScope

    /** Seeds one bill paid fully in cash with endTime set — the storno-eligible baseline. */
    private fun TestDbScope.seedPaidCashBill(amount: String = "30.00") {
        this@BillDeleteClosedDayTest.db = this
        val admin = seed.admin()
        seed.shop()
        val cash = seed.paymentType("Cash", isCash = true)
        val tws = seed.tableWithSession("DCD1")
        seed.fiscalTerminal(deviceId, "TERM-TEST-DCD1")

        val now = currentTimeStamp()
        val bill = seed.historicBill(BillRow(admin.id, tws.sessionId, "DCD-1", amount, amount, now, now))
        seed.historicPayment(bill, cash.id, amount, now)
        fixture = Fixture(bill)
    }

    private fun closeBusinessDay(billId: Long) {
        val now = currentTimeStamp()
        val employee =
            db.sql
                .rows("SELECT employee_id FROM bill WHERE id = ?", billId)
                .single()
                .uuid("employee_id")
        val zBon = db.seed.zBon(db.sql.long("SELECT min(shop_id) FROM shop_info"), employee, start = now, end = now, nummer = 7L)
        db.seed.rows.update("bill", mapOf("zbon_id" to zBon), mapOf("id" to billId))
    }

    private fun deletingReason(billId: Long): String? = db.sql.string("SELECT deleting_reason FROM bill WHERE id = ?", billId)

    private fun reverseBills(billId: Long): Long = db.sql.long("SELECT count(*) FROM bill WHERE deleted_bill_id = ?", billId)

    @Test
    fun `storno of a bill whose business day is closed is rejected with 409`() =
        testDbApp(
            setupData = { it.seedPaidCashBill() },
        ) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val f = fixture!!
            closeBusinessDay(f.billId)

            val response = client.delete("/api/v1/bills/${f.billId}?reason=test") { bearerAuth(token) }
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.Conflict, response.status, "body: $body")
            assertTrue(body.contains("already closed"), "guard must name the closed business day; body: $body")

            // The bill must be untouched — no reverse bill, no deletingReason.
            assertTrue(deletingReason(f.billId) == null)
            assertEquals(0L, reverseBills(f.billId))
        }

    @Test
    fun `storno of an open-day bill still works`() =
        testDbApp(
            setupData = { it.seedPaidCashBill() },
        ) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val f = fixture!!

            val response = client.delete("/api/v1/bills/${f.billId}?reason=test") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, "body: ${response.bodyAsText()}")

            assertNotNull(deletingReason(f.billId))
        }

    /**
     * Storno is a TSE-signed, DSFinV-K-exported reversal. Before the registry fix, DELETE
     * /api/v1/bills/{id} was registered as `Authenticated`, so ANY principal holding a valid JWT
     * could execute one — the manager restriction existed only in the client overlay. These tests
     * pin the server-side rule: storno is manager+ only.
     */
    @Test
    fun `cashier is forbidden from stornoing a bill`() =
        testDbApp(
            setupData = {
                it.seedPaidCashBill()
                it.seed.cashier()
            },
        ) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "cashier", deviceId = deviceId)
            val f = fixture!!

            val response = client.delete("/api/v1/bills/${f.billId}?reason=test") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Forbidden, response.status, "body: ${response.bodyAsText()}")

            // No reversal may have happened.
            assertTrue(deletingReason(f.billId) == null)
            assertEquals(0L, reverseBills(f.billId))
        }

    @Test
    fun `terminal is forbidden from stornoing a bill`() =
        testDbApp(
            setupData = {
                it.seedPaidCashBill()
                it.seed.employee(EmployeeRole.TERMINAL_DEVICE, "TRM001", "terminal")
            },
        ) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "terminal", deviceId = deviceId)
            val f = fixture!!

            val response = client.delete("/api/v1/bills/${f.billId}?reason=test") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Forbidden, response.status, "body: ${response.bodyAsText()}")

            assertTrue(deletingReason(f.billId) == null)
            assertEquals(0L, reverseBills(f.billId))
        }

    /** The fix must not be over-tight: MANAGER keeps storno. */
    @Test
    fun `manager can storno a bill`() =
        testDbApp(
            setupData = {
                it.seedPaidCashBill()
                it.seed.manager()
            },
        ) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "manager", deviceId = deviceId)
            val f = fixture!!

            val response = client.delete("/api/v1/bills/${f.billId}?reason=test") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, "body: ${response.bodyAsText()}")

            assertNotNull(deletingReason(f.billId))
        }
}
