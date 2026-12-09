package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.SeededSession
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.tableRecord
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.ZBonPaidDay
import org.example.project.testutils.seed.zbon.session
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * E2E-2026-09-18 #3/#4: a session with nothing OPEN on it (opened but never ordered, every item
 * cancelled, left behind by an old till) is ended by the Z-Bon instead of refusing it. A session with
 * an OPEN item still blocks the closing.
 */
@Tag("testdb")
class ZBonAbandonedSessionTest {
    private val deviceId = "zbon-abandoned-session-device"
    private lateinit var abandoned: SeededSession

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    @Test
    fun `an item-less open session no longer blocks the Z-Bon and is ended by it`() =
        testDbApp(setupData = {
            setupPaidDay(it.seed)
            abandoned = it.seed.tableWithSession("ZAS2")
        }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)

            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            assertTrue(db.seed.session(abandoned.sessionId).completed)
            assertEquals(TableStatus.FREE, db.seed.tableRecord(abandoned.tableId).tableStatus)
        }

    @Test
    fun `a session with an OPEN item still blocks the Z-Bon`() =
        testDbApp(setupData = {
            setupPaidDay(it.seed)
            val t = it.seed.tableWithSession("ZAS3")
            it.seed.orderItemInSession(t.sessionId, ItemStatus.OPEN)
        }) { client, _ ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)

            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertTrue(response.bodyAsText().contains("ZBON_TABLES_OPEN"))
            assertTrue(response.bodyAsText().contains("occupied by open items"))
        }

    /**
     * One 20.00 item closed by a MANAGER with a 3.00 tip, fully tendered in cash, through the real
     * `BillService` (copied from `ZBonEmployeeTipLineTest.setupTippedDay(closeAsAdmin = false)`), so
     * the closing has open business to close. The session is then closed and the table freed.
     */
    private fun setupPaidDay(seed: TestSeed) {
        ZBonPaidDay(seed, deviceId, "ZAS").seed(tips = "3.00")
    }
}
