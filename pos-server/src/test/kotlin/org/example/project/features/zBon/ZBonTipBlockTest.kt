package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.utils.zBonTipSections
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.billRecord
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.BilledSale
import org.example.project.testutils.seed.zbon.billAndFree
import org.example.project.testutils.testJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * QA emu14 NOTE-5: the Z-Bon's tip block listed every employee's tip, the owner's included, under a
 * total that left the owner out — M001 4 + A001 4 + K001 2 listed, 6.00 totalled.
 *
 * One day, two bills closed through the real `BillService`: a MANAGER's with a 3.00 employee tip
 * (TrinkgeldAN, not revenue) and an ADMIN's with a 2.00 owner tip (TrinkgeldAG, taxed turnover).
 * The response must mark the owner's summary, total only the employee tip, report the owner tip as
 * `adminTip`, and leave every fiscal figure exactly where it was.
 */
@DisplayName("Z-Bon — the tip block separates employee tips from the owner tip (QA emu14 NOTE-5)")
@Tag("testdb")
class ZBonTipBlockTest {
    private val deviceId = "zbon-tip-block-device"

    /** What every bill of the day is sold from. */
    private data class Day(
        val productId: Long,
        val vatId: String,
        val cashPaymentTypeId: Long,
    )

    private var billIds: List<Long> = emptyList()

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    @Test
    fun `employee tips are listed and totalled, the owner tip stands apart, revenue is unchanged`() =
        testDbApp(setupData = { setupMixedTipDay(it.seed) }) { client, db ->
            val recipients = billIds.map { db.seed.billRecord(it).tipRecipient }
            assertEquals(listOf(TipRecipient.EMPLOYEE, TipRecipient.OWNER), recipients, "fixture sanity")

            val dto = createClosing(client)
            val summaries = assertNotNull(dto.employeeSummaries)
            val manager = summaries.single { it.employeeNumber == "ZTB_MGR" }
            val admin = summaries.single { it.employeeNumber == "ZTB_ADM" }

            assertEquals(false, manager.ownerTip, "a MANAGER's tip is an employee tip")
            assertEquals(0, BigDecimal("3.00").compareTo(BigDecimal(manager.amount)))
            // The owner tip lives in adminTip alone; the admin's summary carries no tip.
            assertEquals(false, admin.ownerTip)
            assertEquals(0, BigDecimal.ZERO.compareTo(BigDecimal(admin.amount)), "no owner tip on a summary")

            assertEquals("3.00", dto.totalEmployeeTips, "only the employee tip is totalled")
            assertEquals("2.00", dto.adminTip, "the owner tip is reported as revenue")
            // 20.00 + 20.00 turnover + the 2.00 owner tip; the 3.00 employee tip is not revenue.
            assertEquals("42.00", dto.totalRevenue)
            val vatGross = assertNotNull(dto.vatGroups).sumOf { BigDecimal(it.grossAmount) }
            assertEquals(0, BigDecimal("42.00").compareTo(vatGross), "the VAT groups agree with the revenue")
            assertEquals("45.00", dto.closingBalance, "every cent tendered is in the drawer")

            val tips = zBonTipSections(dto)
            assertEquals(listOf("ZTB_MGR"), tips.employeeTips.map { it.employeeNumber }, "the owner is not listed")
            assertEquals(
                0,
                tips.employeeTips.sumOf { BigDecimal(it.amount) }.compareTo(BigDecimal(assertNotNull(tips.employeeTipTotal))),
                "the total is the sum of the listed lines",
            )
            assertEquals("2.00", tips.ownerTip)
        }

    private suspend fun createClosing(client: io.ktor.client.HttpClient): ZBonDto.ZBonResponseDto {
        val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
        val response = client.post("/api/z-bon") { bearerAuth(token) }
        assertEquals(HttpStatusCode.Created, response.status, "body: ${response.bodyAsText()}")
        return testJson.decodeFromString<ZBonDto.ZBonResponseDto>(response.bodyAsText())
    }

    private fun setupMixedTipDay(seed: TestSeed) {
        seed.shop()
        val admin = seed.admin(employeeNumber = "ZTB_ADM", username = "admin").id
        val manager = seed.manager(employeeNumber = "ZTB_MGR", username = "ztb_mgr").id
        val cash = seed.paymentType("Cash_ZTB", isCash = true)
        val vat19 = seed.defaultVatRates().first()
        SeededTippedDay.fiscalTerminal(seed, deviceId = deviceId, clientId = "TERM-ZTB")
        val category = seed.category("ZTB Cat")
        val product = seed.product(category.id, "ZTB Product", "ZTB_P", "20.0000")
        val day = Day(product.id, vat19, cash.id)
        billIds = listOf(closeTippedBill(seed, manager, "ZTB1", day, tip = "3.00"), closeTippedBill(seed, admin, "ZTB2", day, tip = "2.00"))
    }

    /** One 20.00 item closed by [closer] with [tip], all tendered in cash; the table is then freed. */
    @Suppress("LongParameterList")
    private fun closeTippedBill(
        seed: TestSeed,
        closer: UUID,
        tableName: String,
        day: Day,
        tip: String,
    ): Long = seed.billAndFree(seed.tableWithSession(tableName), BilledSale(closer, day.productId, day.vatId, day.cashPaymentTypeId, deviceId, tip = tip))
}
