package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.SeededSession
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.setSessionOwner
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end coverage for the reported defect: a bill paid with a LEGACY (non-internal) voucher is
 * storno'd, yet the redemption still appears in the Z-Bon's "redeemed vouchers" section.
 *
 * [ZBonVoucherRedeemReversalTest] already covers the Z-Bon *query* side, but it hand-writes
 * `VoucherRedeem.reversedByBill` into its fixture. That leaves the producer unverified: nothing
 * asserts that the real `deleteBill` actually stamps the reversal for a redemption whose
 * `voucherSource` is not INTERNAL (LEGACY/EXTERNAL redemptions carry no `Voucher` row at all).
 * This test drives the real createBill → deleteBill → Z-Bon path instead.
 */
@DisplayName("Z-Bon — LEGACY voucher redemption reversed by storno (end-to-end)")
@Tag("testdb")
class ZBonLegacyVoucherStornoTest {
    private val deviceId = "zbon-legacy-voucher-storno-device"

    /** Ids produced by [setupLegacyVoucherBill], read inside the test body. */
    private data class Fixture(
        val billId: Long,
        val sessionId: Long,
        val tableId: Long,
    )

    private var fixture: Fixture? = null

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private fun closeSessionAndFreeTable(
        db: TestDbScope,
        sessionId: Long,
        tableId: Long,
    ) = db.seed.completeAndFree(SeededSession(tableId, sessionId))

    @Test
    fun `LEGACY redemption reversed by storno is not listed on the Z-Bon`() =
        testDbApp(
            setupData = { setupLegacyVoucherBill(it) },
        ) { client, db ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val f = assertNotNull(fixture)

            val deleteResponse = client.delete("/api/v1/bills/${f.billId}?reason=legacy voucher storno") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, deleteResponse.status, "body: ${deleteResponse.bodyAsText()}")

            // The storno re-opens the session for re-billing — close it again so the day is closable.
            closeSessionAndFreeTable(db, f.sessionId, f.tableId)

            val zBonResponse = client.post("/api/z-bon") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Created, zBonResponse.status, "body: ${zBonResponse.bodyAsText()}")

            val dto = testJson.decodeFromString<ZBonDto.ZBonResponseDto>(zBonResponse.bodyAsText())
            assertTrue(
                dto.voucherRedeems.isNullOrEmpty(),
                "storno'd LEGACY redemption must not appear on the Z-Bon: ${dto.voucherRedeems}",
            )
        }

    private fun setupLegacyVoucherBill(db: TestDbScope) {
        val seed = db.seed
        val admin = seed.admin(employeeNumber = "LVS_ADM", username = "admin")
        seed.shop()
        val vats = seed.defaultVatRates()
        val vat19 = vats.first()
        val cash = seed.paymentType("Cash_LVS", isCash = true)
        val voucherTender = seed.paymentType("Voucher_LVS", isCash = false, isVoucher = true)
        val tws = seed.tableWithSession("LVS1")
        val twsOther = seed.tableWithSession("LVS2")
        val category = seed.category("LVS Cat")
        val product = seed.product(category.id, "LVS Product", "LVS_P", "20.0000")
        SeededTippedDay.fiscalTerminal(seed, deviceId = deviceId, clientId = "TERM-LVS")

        val now = currentTimeStamp()

        // A second, independent cash bill so the closing still has active content after the storno.
        seed.completeAndFree(twsOther)
        val secondBill =
            db.fiscalRows.bill(
                employeeId = admin.id,
                tableSessionId = twsOther.sessionId,
                billNumber = "LVS-OTHER",
                billAmount = BigDecimal("15.00"),
                paidAmount = BigDecimal("15.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
            )
        db.fiscalRows.payment(
            billId = secondBill,
            paymentTypeId = cash.id,
            amount = BigDecimal("15.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        seed.setSessionOwner(tws.sessionId, admin.id)
        val itemId = seed.orderItem(tws.sessionId, product.id, "20.00", vat19)

        val billService = GlobalContext.get().get<BillService>()
        val billId =
            runBlocking {
                billService
                    .createBill(
                        employeeId = admin.id.toString(),
                        deviceId = deviceId,
                        request =
                            BillDto.CreateBillRequestDto(
                                tableSessionId = tws.sessionId,
                                orderItems = listOf(itemId),
                                billAmount = "20.00",
                                tips = "0.00",
                                payments =
                                    listOf(
                                        PaymentDto.PaymentRequest(amount = "20.00", paymentTypeId = voucherTender.id),
                                    ),
                                voucherRedeem =
                                    listOf(
                                        VoucherDto.RedeemVoucherRequestDto(
                                            voucherNumber = "ALT-LVS-1",
                                            redeemedAmount = "20.00",
                                            voucherSource = VoucherSourceType.LEGACY,
                                        ),
                                    ),
                            ),
                    ).billId
            }

        fixture = Fixture(billId = billId, sessionId = tws.sessionId, tableId = tws.tableId)
    }
}
