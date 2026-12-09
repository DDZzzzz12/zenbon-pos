package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.headers
import org.example.project.testutils.seed.closing.linesOf
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Service-level regression test for [org.example.project.features.zBon.data.service.ZBonServiceImpl.createReport]
 * covering the Pfand split (spec 2026-07-09 §2.1): a bill carrying a deposit item and a
 * deposit-return item must yield separate PFAND lines on the Z-Bon's aggregate Kassenbuch
 * entry, with the STANDARD line for that VAT rate reduced accordingly and the entry total
 * invariant (sum of lines == net cash amount) preserved.
 *
 * Fixture is deliberately chosen so deposit (+0.25) and return (-0.15) do NOT cancel out,
 * making both the STANDARD reduction and both PFAND lines independently visible:
 *   drink 2.00 + deposit 0.25 + leergut -0.15 = gross 2.10, all cash, all VAT 19%.
 */
@DisplayName("Z-Bon createReport — Pfand split")
@Tag("testdb")
class ZBonPfandSplitTest {
    @Test
    fun `z-bon splits deposit and return into PFAND lines and reduces the STANDARD line`() =
        testDbApp(
            setupData = { setupPfandDay(it) },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Created, response.status, "body: ${response.bodyAsText()}")

            run {
                val header = db.headers().maxBy { it.id }
                assertTrue(header.isZbonAggregate)

                val lines = db.seed.linesOf(header.id)

                val pfandLines = lines.filter { it.kind == KassenbuchLineKind.PFAND }
                assertEquals(2, pfandLines.size, "expected exactly 2 PFAND lines (deposit + return)")

                val depositLine = pfandLines.first { it.belegtext!!.startsWith("TEPfand") }
                assertEquals(0, BigDecimal("0.25").compareTo(depositLine.vorzBetrag))
                assertEquals("19", depositLine.ustSatz)

                val returnLine = pfandLines.first { it.belegtext!!.startsWith("TELeergut") }
                assertEquals(0, BigDecimal("-0.15").compareTo(returnLine.vorzBetrag))
                assertEquals("19", returnLine.ustSatz)

                val std19 = lines.first { it.kind == KassenbuchLineKind.STANDARD && it.ustSatz == "19" }
                // gross 2.10 - deposit 0.25 - return(-0.15) = 2.00
                assertEquals(0, BigDecimal("2.00").compareTo(std19.vorzBetrag))

                // Entry total invariant: STANDARD 2.00 + deposit 0.25 + return -0.15 = 2.10 (all cash)
                assertEquals(0, BigDecimal("2.10").compareTo(header.totalAmount))
            }
        }

    private fun setupPfandDay(db: TestDbScope) {
        val seed = db.seed
        val admin = seed.admin()
        seed.shop()
        val vats = seed.defaultVatRates() // [0]=19% Normal, [1]=7% Reduced
        val cash = seed.paymentType("Cash", isCash = true)
        val tws = seed.tableWithSession("PF1")
        val category = seed.category("Pfand Cat")
        val drink = seed.product(category.id, "Cola", "COLA").id
        val pfand = seed.product(category.id, "Pfand Einweg", "PF25").id
        val leergut = seed.product(category.id, "Leergut Einweg", "LG25").id

        // No product repository writes the two flags with a chosen value; the old fixture set them on the entity.
        seed.rows.update("product", mapOf("is_deposit" to true), mapOf("id" to pfand))
        seed.rows.update("product", mapOf("is_deposit_return" to true), mapOf("id" to leergut))

        val now = currentTimeStamp()

        // Terminal for the token's deviceId (no X-Device-ID header at login => "unknown")
        db.fiscalRows.terminal(clientId = "TERM-TEST", deviceId = "unknown", registeredAt = now)

        // Close the session and free the table so Z-Bon validation passes
        seed.completeAndFree(tws)

        val vat19 = vats[0]

        val bill =
            db.fiscalRows.bill(
                employeeId = admin.id,
                tableSessionId = tws.sessionId,
                billNumber = "PFAND-1",
                billAmount = BigDecimal("2.10"),
                paidAmount = BigDecimal("2.10"),
                tips = BigDecimal("0.00"),
                startTime = now,
                endTime = now,
                isTraining = false,
            )

        db.fiscalRows.billVatDetail(
            billId = bill,
            vatId = vat19,
            netAmount = BigDecimal("1.76"),
            vatAmount = BigDecimal("0.34"),
            totalAmount = BigDecimal("2.10"),
        )

        db.fiscalRows.payment(
            billId = bill,
            paymentTypeId = cash.id,
            amount = BigDecimal("2.10"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        fun item(
            productId: Long,
            price: String,
        ) = db.fiscalRows.orderItem(
            sessionId = tws.sessionId,
            billId = bill,
            productId = productId,
            unitPrice = BigDecimal(price),
            finalPrice = BigDecimal(price),
            vatId = vat19,
            itemStatus = ItemStatus.PAID,
            takeAway = false,
        )

        item(drink, "2.00")
        item(pfand, "0.25")
        item(leergut, "-0.15")
    }
}
