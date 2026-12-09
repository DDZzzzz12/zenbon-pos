package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.SeededSession
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.unknownDeviceTerminal
import org.example.project.testutils.testJson
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Regression coverage for two Z-Bon correctness fixes:
 *
 * 1. A voucher redemption reversed by a storno (deleteBill stamps `voucher_redeem.reversed_by_bill_id`)
 *    must NOT show up on the Z-Bon — the rest of the report already excludes storno'd bills.
 *
 * 2. A storno'd sale leaves the Z-Bon's payment summaries: neither the original's payment nor the
 *    reversal may skew the day's payment-type totals.
 */
@DisplayName("Z-Bon — voucher redemption reversal + storno")
@Tag("testdb")
class ZBonVoucherRedeemReversalTest {
    private fun closeSessionAndFreeTable(
        db: TestDbScope,
        sessionId: Long,
        tableId: Long,
    ) = db.seed.completeAndFree(SeededSession(tableId, sessionId))

    @Test
    fun `redemption reversed by storno is not listed on the Z-Bon`() =
        testDbApp(
            setupData = { setupVoucherStornoReversed(it) },
        ) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Created, response.status, "body: ${response.bodyAsText()}")

            val dto = testJson.decodeFromString<ZBonDto.ZBonResponseDto>(response.bodyAsText())
            assertTrue(dto.voucherRedeems.isNullOrEmpty(), "reversed redemption must not appear: ${dto.voucherRedeems}")
        }

    private fun setupVoucherStornoReversed(db: TestDbScope) {
        val seed = db.seed
        val rows = db.fiscalRows
        val admin = seed.admin().id
        seed.shop()
        val vats = seed.defaultVatRates()
        val cash = seed.paymentType("Cash", isCash = true).id
        val voucherType = seed.paymentType("Voucher", isCash = false, isVoucher = true).id
        val tws1 = seed.tableWithSession("VR1")
        val tws2 = seed.tableWithSession("VR2")
        val category = seed.category("Voucher Redeem Cat")
        val product = seed.product(category.id, "Voucher Redeem Product", "VRP001").id

        val now = currentTimeStamp()

        // Terminal for the token's deviceId (no X-Device-ID header at login => "unknown")
        db.unknownDeviceTerminal()

        // Close the sessions and free the tables so Z-Bon validation passes
        listOf(tws1, tws2).forEach { seed.completeAndFree(it) }
        val session1 = tws1.sessionId
        val session2 = tws2.sessionId
        val vat19 = vats[0]

        // Normal cash bill so the report has active content
        val normalBill =
            rows.bill(
                employeeId = admin,
                tableSessionId = session1,
                billNumber = "VR-NORMAL",
                billAmount = BigDecimal("50.00"),
                paidAmount = BigDecimal("50.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
            )
        rows.payment(
            billId = normalBill,
            paymentTypeId = cash,
            amount = BigDecimal("50.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        // Voucher-paid bill that was storno'd — this is the state deleteBill produces:
        // reverse bill created, original stamped deletingReason, voucher payment REFUNDED,
        // and (the fix under test) the VoucherRedeem stamped reversedByBill.
        // (The H2 test stamped the original's deletingReason after writing the reversal; it is written with it here.)
        val voucherBill =
            rows.bill(
                employeeId = admin,
                tableSessionId = session2,
                billNumber = "VR-ORIG",
                billAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("10.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                deletingReason = "VR-REV : storno test",
            )
        val reverseBill =
            rows.bill(
                employeeId = admin,
                tableSessionId = session2,
                billNumber = "VR-REV",
                billAmount = BigDecimal("-10.00"),
                paidAmount = BigDecimal("-10.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                deletedBillId = voucherBill,
            )

        val voucherPayment =
            rows.payment(
                billId = voucherBill,
                paymentTypeId = voucherType,
                amount = BigDecimal("10.00"),
                currency = "EUR",
                paymentStatus = PaymentStatus.REFUNDED,
                paymentTime = now,
                refundTime = now,
                refundedBillId = reverseBill,
            )

        val voucherItem =
            rows.orderItem(
                sessionId = session2,
                productId = product,
                billId = voucherBill,
                unitPrice = BigDecimal("25.00"),
                finalPrice = BigDecimal("25.00"),
                itemStatus = ItemStatus.PAID,
                vatId = vat19,
                takeAway = false,
            )
        val voucher =
            rows.voucher(
                orderItemId = voucherItem,
                voucherNumber = "V-REV-1",
                originalValue = BigDecimal("25.00"),
                remainingValue = BigDecimal("25.00"),
                createdAt = now,
            )
        rows.voucherRedeem(
            voucherId = voucher,
            paymentId = voucherPayment,
            redeemAmount = BigDecimal("10.00"),
            redeemedAt = now,
            voucherType = VoucherSourceType.INTERNAL,
            voucherNumber = "V-REV-1",
            reversedByBillId = reverseBill,
        )
    }

    /** Ids created by [setupOpenCashBillForStorno], readable inside the test body. */
    private data class StornoFixture(
        val billId: Long,
        val cashTypeId: Long,
        val cardTypeId: Long,
        val sessionId: Long,
        val tableId: Long,
    )

    private var stornoFixture: StornoFixture? = null

    /** A second, independent normal cash bill so the report keeps active content after a storno. */
    private data class SecondBillFixture(
        val sessionId: Long,
        val tableId: Long,
    )

    private var secondBillFixture: SecondBillFixture? = null

    /** Device identity for the terminal-capability ceiling — matches the fiscal+registered
     * Terminal seeded below, so DELETE /api/v1/bills/{id} clears it. */
    private val stornoDeviceId = "zbon-storno-device"

    private fun setupOpenCashBillForStorno(db: TestDbScope) {
        val seed = db.seed
        val rows = db.fiscalRows
        val admin = seed.admin().id
        seed.shop()
        val cash = seed.paymentType("Cash", isCash = true).id
        val card = seed.paymentType("Card", isCash = false).id
        val tws = seed.tableWithSession("PC1")
        val twsOther = seed.tableWithSession("PC2")
        SeededTippedDay.fiscalTerminal(seed, deviceId = stornoDeviceId, clientId = "TERM-TEST-PC1")

        val now = currentTimeStamp()
        seed.completeAndFree(tws)
        seed.completeAndFree(twsOther)

        val bill =
            rows.bill(
                employeeId = admin,
                tableSessionId = tws.sessionId,
                billNumber = "PC-1",
                billAmount = BigDecimal("30.00"),
                paidAmount = BigDecimal("30.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
            )
        rows.payment(
            billId = bill,
            paymentTypeId = cash,
            amount = BigDecimal("30.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        // A second, independent cash bill so the report always has active content, even
        // after the first bill is reversed by a storno.
        val secondBill =
            rows.bill(
                employeeId = admin,
                tableSessionId = twsOther.sessionId,
                billNumber = "PC-2",
                billAmount = BigDecimal("15.00"),
                paidAmount = BigDecimal("15.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
            )
        rows.payment(
            billId = secondBill,
            paymentTypeId = cash,
            amount = BigDecimal("15.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        stornoFixture =
            StornoFixture(
                billId = bill,
                cashTypeId = cash,
                cardTypeId = card,
                sessionId = tws.sessionId,
                tableId = tws.tableId,
            )
        secondBillFixture = SecondBillFixture(twsOther.sessionId, twsOther.tableId)
    }

    @Test
    fun `storno removes the sale from Z-Bon payment summaries`() =
        testDbApp(
            setupData = { setupOpenCashBillForStorno(it) },
        ) { client, db ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = stornoDeviceId)
            val f = stornoFixture!!

            val deleteResponse = client.delete("/api/v1/bills/${f.billId}?reason=test") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, deleteResponse.status, "body: ${deleteResponse.bodyAsText()}")

            // Storno of a non-quick-sale bill re-opens the table session for re-billing — close it
            // again so the day can be closed by a Z-Bon, exactly as an operator would in practice.
            closeSessionAndFreeTable(db, f.sessionId, f.tableId)

            val zBonResponse = client.post("/api/z-bon") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Created, zBonResponse.status, "body: ${zBonResponse.bodyAsText()}")

            val dto = testJson.decodeFromString<ZBonDto.ZBonResponseDto>(zBonResponse.bodyAsText())
            val payments = assertNotNull(dto.paymentSummary)

            // The whole sale was reversed: the original bill's cash payment may not contribute. Only
            // the second, untouched bill's cash payment (15.00) remains.
            val cashSummary = payments.find { it.paymentName == "Cash" }
            assertEquals("15.00", cashSummary?.amount, "body: ${zBonResponse.bodyAsText()}")
            val cardSummary = payments.find { it.paymentName == "Card" }
            assertTrue(cardSummary == null, "Card summary must not appear: $cardSummary, body: ${zBonResponse.bodyAsText()}")

            assertEquals("30.00", dto.refundAmount, "body: ${zBonResponse.bodyAsText()}")
        }
}
