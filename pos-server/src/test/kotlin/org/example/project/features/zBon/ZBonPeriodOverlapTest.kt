package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.fiscal.count
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.ZBonPaidDay
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * NEW-25 (adminApp UI review, merged pass): a Z-Bon whose period would overlap an existing closing
 * of the shop is a business refusal. The repository's overlap guard used to escape as a bare
 * `IllegalStateException` and the route answered **500 INTERNAL_ERROR**; it now answers a
 * **409 `ZBON_PERIOD_OVERLAP`** problem, and nothing is written (no third Z-Bon, no Z-number used).
 *
 * The overlap is produced the way the QA seed produced it: an older closing (lower id) whose end
 * time lies after the end time of the newest closing, which is where the next period would start.
 */
@Tag("testdb")
class ZBonPeriodOverlapTest {
    private val deviceId = "zbon-period-overlap-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    @Test
    fun `an overlapping period answers 409 ZBON_PERIOD_OVERLAP and writes nothing`() =
        testDbApp(setupData = {
            ZBonPaidDay(it.seed, deviceId, "ZPO").seed()
            seedInconsistentClosings(it)
        }) { client, db ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)

            val response = client.post("/api/z-bon") { bearerAuth(token) }
            val body = response.bodyAsText()

            assertEquals(HttpStatusCode.Conflict, response.status, body)
            assertTrue(body.contains(PosErrorCode.ZBON_PERIOD_OVERLAP.name), body)
            assertEquals(2L, db.count("zbon"), "a refused closing must not create a Z-Bon")
        }

    /**
     * Z-Bon 1 ends tomorrow, Z-Bon 2 (the newest row) ended yesterday: the next period starts yesterday. Both are
     * booked by the admin (the H2 test took `Employee.all().first()`; nothing reads who closed them).
     */
    private fun seedInconsistentClosings(db: TestDbScope) {
        val shopId = db.seed.firstShop().shopId
        val employee = db.seed.employeeByUsername("admin").id
        val now = currentTimeStamp()
        newClosing(db, shopId, employee, number = 1L, end = now.plusDays(1))
        newClosing(db, shopId, employee, number = 2L, end = now.plusDays(-1))
    }

    private fun newClosing(
        db: TestDbScope,
        shopId: Long,
        employee: UUID,
        number: Long,
        end: LocalDateTime,
    ) {
        db.fiscalRows.zBon(
            shopId = shopId,
            employeeId = employee,
            startTime = end.plusDays(-1),
            endTime = end,
            createdAt = end,
            zbonNummer = number,
            totalDiscounts = BigDecimal.ZERO,
            adminTip = BigDecimal.ZERO,
            trainingRevenue = BigDecimal.ZERO,
            trainingBillCount = 0,
            refundAmount = BigDecimal.ZERO,
            stornoBillCount = 0,
        )
    }

    private fun LocalDateTime.plusDays(days: Long): LocalDateTime = toJavaLocalDateTime().plusDays(days).toKotlinLocalDateTime()
}
