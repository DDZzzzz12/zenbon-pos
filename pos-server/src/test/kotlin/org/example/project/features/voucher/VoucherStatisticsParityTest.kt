package org.example.project.features.voucher

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.voucher.VoucherInvalidationSource
import org.example.project.features.bill.domain.models.NewBill
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.voucher.domain.models.NewVoucher
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.money.Decimal
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Pins `GET /api/vouchers/statistics` to the figures the SQL `SUM`s produced before the statistics became exact
 * Kotlin sums: the same five vouchers as `VoucherRepositoryContract` (two sub-euro values, a fully redeemed and an
 * invalidated voucher, and one at the column's maximum) must read the same strings. On TestDb (step 5 S4c): the
 * issue bill, its lines and the vouchers go through the repositories (a voucher is sold ACTIVE at its value, then
 * debited or invalidated as the bill path would).
 */
@Tag("testdb")
class VoucherStatisticsParityTest {
    private fun TestSeed.seedFiveVouchers() {
        val at = LocalDateTime(2030, 1, 1, 10, 0, 0)
        val admin = admin()
        shop()
        val vat = defaultVatRates().first()
        val category = category("Voucher Parity Cat")
        val product = product(category.id, "Voucher Parity Product", "VPP001")
        val session = tableWithSession("VP1").sessionId

        val issueBill =
            write {
                repository<BillRepository>().insert(
                    NewBill(
                        billNumber = "VPARITY-ISSUE",
                        employeeId = admin.id,
                        tipRecipient = TipRecipient.EMPLOYEE,
                        tableSessionId = session,
                        billAmount = Decimal.parse("100000075.29"),
                        discountAmount = Decimal.ZERO,
                        promotionAmount = Decimal.ZERO,
                        paidAmount = Decimal.parse("100000075.29"),
                        tips = Decimal.ZERO,
                        startTime = at,
                        endTime = at,
                        isTraining = false,
                        terminalId = null,
                    ),
                )
            }

        fun voucher(
            number: String,
            original: String,
            remaining: String,
            invalidated: Boolean = false,
            fullyRedeemed: Boolean = false,
        ) {
            val line = orderItem(session, product.id, original, vat, ItemStatus.PAID)
            write {
                repository<OrderItemRepository>().markPaid(listOf(line), issueBill)
                val vouchers = repository<VoucherRepository>()
                val id = vouchers.create(NewVoucher(number, line, Decimal.parse(original))).id
                when {
                    invalidated -> check(vouchers.invalidateIfUnused(id, "parity", VoucherInvalidationSource.ORDER_CANCELLED))
                    remaining != original ->
                        check(vouchers.compareAndSetBalance(id, Decimal.parse(original), Decimal.parse(remaining), if (fullyRedeemed) at else null))
                }
            }
        }

        voucher("VPARITY-A", "0.10", "0.10")
        voucher("VPARITY-B", "0.20", "0.00", fullyRedeemed = true)
        voucher("VPARITY-C", "50.00", "30.00")
        voucher("VPARITY-D", "25.00", "0.00", invalidated = true)
        voucher("VPARITY-E", "99999999.99", "99999999.99")
    }

    @Test
    fun `statistics read the strings the SQL sums produced`() =
        testDbApp(setupData = { db -> db.seed.seedFiveVouchers() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.get("/api/vouchers/statistics") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, "body: ${response.bodyAsText()}")

            val dto = testJson.decodeFromString<VoucherDto.VoucherStatisticsDto>(response.bodyAsText())

            assertEquals(5L, dto.totalVouchers, "totalVouchers")
            assertEquals(3L, dto.activeVouchers, "activeVouchers")
            assertEquals(1L, dto.fullyRedeemedVouchers, "fullyRedeemedVouchers")
            assertEquals(1L, dto.invalidatedVouchers, "invalidatedVouchers")
            assertEquals("100000075.29", dto.totalValueIssued, "totalValueIssued")
            assertEquals("100000030.09", dto.totalValueRemaining, "totalValueRemaining")
            assertEquals("25.00", dto.totalValueInvalidated, "totalValueInvalidated")
            assertEquals("20.20", dto.totalValueRedeemed, "totalValueRedeemed")
        }
}
