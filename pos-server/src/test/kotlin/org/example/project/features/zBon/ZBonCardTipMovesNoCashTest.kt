package org.example.project.features.zBon

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.bill.PaymentStatus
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
import kotlin.test.assertNotNull

/**
 * Integration regression test: a fiscal day whose only bill is tipped and settled ENTIRELY by card.
 * One bill of 100.00 gross tipped 30.00, paid by a single 130.00 card payment — reachable through
 * the production invariant "sum of payments = billAmount - promotions + tips". Nothing at all was
 * tendered in cash, so no cash moved: netCashAmount is 0.00 and the drawer is left untouched.
 *
 * **It read -30.00 before plan 2026-09-16 P1.3, and that was an artifact rather than a fact.** The
 * employee tip was stored as a 0 %-rate `BillVatDetail` row purely so the signed receipt balanced,
 * so `revenueGross` saw only 100.00 while the card leg subtracted the full 130.00 tender — a 30.00
 * phantom cash outflow on a day no coin was touched. P1.1 removed the fake VAT row and P1.3 adds the
 * non-taxable tip back to the derivation explicitly, so the two sides agree again. There is no cash
 * payment anywhere in this fixture (see [setupNegativeNetCashDay]), which is why 0.00 is the answer.
 *
 * Still pins the signed-accumulation Kassenbuch semantics on the REAL Z-Bon path: the legacy
 * "isIncoming ? +abs : -abs" math cannot produce this line sequence (+100.00 turnover, +30.00 tip,
 * -130.00 card tender, netting to zero). Assertions deliberately target the persisted
 * KassenbuchHeader/line balances, not dto.closingBalance.
 *
 * **The class was named `ZBonNegativeNetCashTest` and no longer pins a negative `netCashAmount` —
 * it pins the opposite.** Renamed 2026-09-16 to say what it asserts. Note the consequence: after
 * P1.3 **no test pins a genuinely negative `netCashAmount` through the real Z-Bon path**. A
 * card-paid tip was the documented route to one, and it is now correctly 0.00. A real negative
 * drawer movement needs a different fixture — non-cash tender exceeding cash revenue by some
 * mechanism other than a tip — and none exists yet.
 */
@DisplayName("Z-Bon createReport — a card-paid employee tip moves no cash")
@Tag("testdb")
class ZBonCardTipMovesNoCashTest {
    @Test
    fun `a day settled entirely by card leaves the kassenbuch balance unchanged`() =
        testDbApp(
            setupData = { setupNegativeNetCashDay(it) },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Created, response.status, "body: ${response.bodyAsText()}")

            run {
                val header =
                    assertNotNull(
                        db.headers().maxByOrNull { it.id },
                        "Z-Bon should have created a kassenbuch entry",
                    )
                // Nothing was tendered in cash, so the drawer neither gained nor lost.
                assertEquals(0, BigDecimal("0.00").compareTo(header.totalAmount))
                assertEquals(0, BigDecimal("0.00").compareTo(header.currentBalance)) // opening balance 0

                val lines = db.seed.linesOf(header.id)
                assertEquals(3, lines.size, "19 % turnover, the non-taxable tip, and the card tender")
                // Signed accumulation across all three: +100.00 turnover, +30.00 tip, -130.00 card.
                val expectedSubBalances = listOf("100.00", "130.00", "0.00").map { BigDecimal(it) }
                expectedSubBalances.zip(lines.map { it.subBalance }).forEachIndexed { i, (exp, act) ->
                    assertEquals(0, exp.compareTo(act), "subBalance[$i]: expected $exp, got $act")
                }
            }
        }

    private fun setupNegativeNetCashDay(db: TestDbScope) {
        val seed = db.seed
        val admin = seed.admin()
        seed.shop()
        val vats = seed.defaultVatRates() // [0]=19% Normal
        val card = seed.paymentType("Card", isCash = false)
        val tws = seed.tableWithSession("ZNC1")
        val now = currentTimeStamp()

        // Terminal for the token's deviceId (no X-Device-ID header at login => "unknown")
        db.fiscalRows.terminal(clientId = "TERM-TEST", deviceId = "unknown", registeredAt = now)

        // Close the session and free the table so Z-Bon validation passes
        seed.completeAndFree(tws)

        // Production invariant (BillServiceImpl): sum(payments) = billAmount - promotions + tips
        // => 130.00 = 100.00 - 0.00 + 30.00, all on ONE card payment.
        val bill =
            db.fiscalRows.bill(
                employeeId = admin.id,
                tableSessionId = tws.sessionId,
                billNumber = "ZNC-1",
                billAmount = BigDecimal("100.00"),
                paidAmount = BigDecimal("130.00"),
                tips = BigDecimal("30.00"),
                startTime = now,
                endTime = now,
            )

        db.fiscalRows.billVatDetail(
            billId = bill,
            vatId = vats[0],
            netAmount = BigDecimal("84.03"),
            vatAmount = BigDecimal("15.97"),
            totalAmount = BigDecimal("100.00"),
        )

        db.fiscalRows.payment(
            billId = bill,
            paymentTypeId = card.id,
            amount = BigDecimal("130.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )
    }
}
