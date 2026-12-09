package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbon.headersWhere
import org.example.project.testutils.seed.zbon.zBons
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Slice 4c-2c: a closing that contains a receivable **cleared at the till** alongside an ordinary
 * sale. The clearing is money for a sale already booked, so it must not be counted as revenue again,
 * and the drawer derivation cannot express it on its own — the fix is three explicit terms.
 *
 * | Clearing | totalPosRevenue | drawer (aggregate CASH_SALE) |
 * |----------|-----------------|------------------------------|
 * | cash 23  | 100.00          | 123.00                       |
 * | card 23  | 100.00          | 100.00                       |
 *
 * The card row is the one the old derivation broke: without the exclusion it would subtract the
 * card leg and read 77.00 — a phantom shortfall every closing.
 */
@DisplayName("Z-Bon createReport — a receivable cleared at the till (4c-2c)")
@Tag("testdb")
class ZBonReceivableClearingTest {
    @Test
    fun `a cash clearing raises the drawer without becoming revenue`() =
        testDbApp(setupData = { setupDay(it, cashClearing = true) }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Created, response.status, "body: ${response.bodyAsText()}")

            run {
                val report = latestReport(db)
                assertEquals(0, BigDecimal("100.00").compareTo(report.totalPosRevenue), "the clearing is not revenue")
                assertEquals(0, BigDecimal("23.00").compareTo(report.totalReceivableCleared), "23.00 was cleared")
                assertEquals(0, BigDecimal("123.00").compareTo(aggregateDrawer(db)), "the cash clearing is in the drawer")
            }
        }

    @Test
    fun `a card clearing changes neither revenue nor the drawer`() =
        testDbApp(setupData = { setupDay(it, cashClearing = false) }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Created, response.status, "body: ${response.bodyAsText()}")

            run {
                val report = latestReport(db)
                assertEquals(0, BigDecimal("100.00").compareTo(report.totalPosRevenue), "the clearing is not revenue")
                assertEquals(0, BigDecimal("23.00").compareTo(report.totalReceivableCleared), "23.00 was cleared")
                // The whole point: a card clearing is NOT subtracted as if it were non-cash revenue.
                assertEquals(0, BigDecimal("100.00").compareTo(aggregateDrawer(db)), "no phantom 77.00 shortfall")
            }
        }

    private fun latestReport(db: TestDbScope): ZBonRecord =
        assertNotNull(
            db.seed.zBons().maxByOrNull { it.id },
            "a Z-report should have been created",
        )

    /** The takings booked into the fiscal cash book — the aggregate CASH_SALE entry's signed total. */
    private fun aggregateDrawer(db: TestDbScope): BigDecimal =
        assertNotNull(
            db.headersWhere("is_zbon_aggregate = TRUE").maxByOrNull { it.id },
            "the Z-Bon should have booked its aggregate cash entry",
        ).totalAmount

    /** One ordinary 100.00 cash sale plus one 23.00 clearing settled by cash or card. */
    private fun setupDay(
        db: TestDbScope,
        cashClearing: Boolean,
    ) {
        val seed = db.seed
        val admin = seed.admin().id
        val shop = seed.shop()
        val vats = seed.defaultVatRates() // [0]=19% Normal
        val cash = seed.paymentType("Bar", isCash = true)
        val clearingTender =
            if (cashClearing) cash else seed.paymentType("Karte", isCash = false)
        val tws = seed.tableWithSession("ZRC1")
        val now = currentTimeStamp()

        db.fiscalRows.terminal(clientId = "TERM-TEST", deviceId = "unknown", registeredAt = now)

        seed.completeAndFree(tws)

        // Ordinary sale: 100.00 @19%, paid cash.
        val saleBill =
            db.fiscalRows.bill(
                employeeId = admin,
                tableSessionId = tws.sessionId,
                billNumber = "ZRC-SALE",
                billAmount = BigDecimal("100.00"),
                paidAmount = BigDecimal("100.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
            )
        db.fiscalRows.billVatDetail(
            billId = saleBill,
            vatId = vats[0],
            netAmount = BigDecimal("84.03"),
            vatAmount = BigDecimal("15.97"),
            totalAmount = BigDecimal("100.00"),
        )
        db.fiscalRows.payment(
            billId = saleBill,
            paymentTypeId = cash.id,
            amount = BigDecimal("100.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        // An issued receivable, opened on some earlier Vorgang, cleared here at the counter.
        val invoice =
            db.fiscalRows.salesInvoice(
                shopId = shop.shopId,
                revenueOrigin = RevenueOrigin.POS_RECEIVABLE,
                status = SalesInvoiceStatus.ISSUED,
                buyerName = "Catering Nord GmbH",
                issueDate = now,
                serviceDate = now,
                billId = saleBill,
            )

        val clearingBill =
            db.fiscalRows.bill(
                employeeId = admin,
                tableSessionId = tws.sessionId,
                billNumber = "ZRC-CLR",
                billAmount = BigDecimal("23.00"),
                paidAmount = BigDecimal("23.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                clearsSalesInvoiceId = invoice,
            )
        db.fiscalRows.payment(
            billId = clearingBill,
            paymentTypeId = clearingTender.id,
            amount = BigDecimal("23.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
            createsReceivable = false,
        )
    }
}
