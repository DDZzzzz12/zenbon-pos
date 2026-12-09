package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.headerIds
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.ZBonPaidDay
import org.example.project.testutils.seed.zbon.headersWhere
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * E2E-2026-09-18 #8: the till recorded the drawer count (a TSE-signed Kassendifferenz) and only then
 * asked for the Z-Bon, so a refused closing left the difference booked outside any closing. The count
 * now travels in the Z-Bon request and is booked only after the closing's preconditions pass.
 */
@Tag("testdb")
class ZBonCountInsideClosingTest {
    private val deviceId = "zbon-count-inside-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private fun shortages(db: TestDbScope) = db.headersWhere("entry_type = ?", KassenbuchEntryType.CASH_SHORTAGE)

    @Test
    fun `a refused closing books no Kassendifferenz`() =
        testDbApp(setupData = {
            setupPaidDay(it)
            val t = it.seed.tableWithSession("ZCC2")
            it.seed.orderItemInSession(t.sessionId, ItemStatus.OPEN)
        }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val entriesBefore = db.headerIds().size

            val response =
                client.post("/api/z-bon") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody("""{"countedAmount":"1.00"}""") // far below the drawer: would book a shortage
                }

            assertTrue(response.status.value in 400..499, response.bodyAsText())
            assertEquals(entriesBefore, db.headerIds().size, "no Kassendifferenz may be booked")
        }

    @Test
    fun `an accepted closing books the difference and closes`() =
        testDbApp(setupData = { setupPaidDay(it) }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)

            val response =
                client.post("/api/z-bon") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody("""{"countedAmount":"18.00"}""") // the drawer holds 23.00
                }

            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val shortage =
                assertNotNull(
                    shortages(db).firstOrNull(),
                    "the counted 5.00 shortfall is booked",
                )
            assertEquals(0, BigDecimal("-5.00").compareTo(shortage.totalAmount), "got ${shortage.totalAmount}")
        }

    @Test
    fun `no body still closes exactly as before and books no count`() =
        testDbApp(setupData = { setupPaidDay(it) }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)

            val response = client.post("/api/z-bon") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            assertEquals(0, shortages(db).size)
        }

    /**
     * One 20.00 item closed by a MANAGER with a 3.00 tip, fully tendered in cash, through the real
     * `BillService` (copied from `ZBonEmployeeTipLineTest.setupTippedDay(closeAsAdmin = false)`), so
     * the closing has open business to close. The session is then closed and the table freed.
     */
    private fun setupPaidDay(db: TestDbScope) {
        ZBonPaidDay(db.seed, deviceId, "ZCC").seed(tips = "3.00")
    }
}
