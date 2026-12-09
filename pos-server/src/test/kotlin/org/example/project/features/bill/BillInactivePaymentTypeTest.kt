package org.example.project.features.bill

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationHub
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.sales.SeededRebookFixture
import org.example.project.testutils.seed.sales.SeededRebookFixture.SaleSpec
import org.example.project.testutils.seed.sales.SeededRebookFixture.Tender
import org.example.project.testutils.seed.sales.setPaymentTypeActive
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * MD-06: a deactivated payment type takes no NEW money. The live QA pass booked a bill and rebooked
 * another onto a type deleted (soft, `is_active = false`) minutes earlier — the till's picker hid it,
 * the server did not. Historic bills keep their type: a storno of one still refunds through it.
 */
@Tag("testdb")
@DisplayName("A deactivated payment type takes no new payments")
class BillInactivePaymentTypeTest {
    private val deviceId = "md06-inactive-tender-device"
    private lateinit var db: TestDbScope
    private lateinit var fixture: SeededRebookFixture

    @AfterEach
    fun tearDown() {
        NotificationHub.resetForTest()
        BillNumberTracker.clearAll()
    }

    private fun deactivate(paymentTypeId: Long) = db.seed.setPaymentTypeActive(paymentTypeId, false)

    private fun rebookTo(
        amount: String,
        paymentTypeId: Long,
    ) = BillDto.RebookRequestDto(
        payments = listOf(PaymentDto.PaymentRequest(amount = amount, paymentTypeId = paymentTypeId)),
        voucherRedeem = emptyList(),
        tips = "0.00",
    )

    @Test
    fun `a new bill with a deactivated type is refused with 409`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, deviceId)
            val error =
                assertFailsWith<PosException> {
                    fixture.closeSale(SaleSpec(recipient = TipRecipient.EMPLOYEE, tender = Tender.CARD, tenderInactive = true))
                }

            assertEquals(PosErrorCode.PAYMENT_TYPE_INACTIVE, error.code)
            assertEquals(HttpStatusCode.Conflict, error.httpStatus)
            assertEquals(0L, db.sql.long("SELECT count(*) FROM bill"), "a refused bill must leave no row")
        }

    @Test
    fun `a Zahlartwechsel onto a deactivated type is refused before the Storno`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, deviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE, payByCard = false)
            deactivate(sale.cardTypeId)

            val error = assertFailsWith<PosException> { fixture.rebook(sale, rebookTo("23.00", sale.cardTypeId)) }

            assertEquals(PosErrorCode.PAYMENT_TYPE_INACTIVE, error.code)
            assertEquals(HttpStatusCode.Conflict, error.httpStatus)
            assertEquals(0L, db.sql.long("SELECT count(*) FROM bill WHERE deleted_bill_id = ?", sale.billId), "the original must not be stornoed")
        }

    @Test
    fun `a historic bill keeps its deactivated type and can still be stornoed`() =
        testDbApp { _, scope ->
            db = scope
            fixture = SeededRebookFixture(scope.seed, deviceId)
            val sale = fixture.closeSale(TipRecipient.EMPLOYEE, payByCard = true)
            deactivate(sale.cardTypeId)

            fixture.storno(sale)

            assertEquals(
                listOf(sale.cardTypeId),
                db.sql.longs("SELECT payment_type_id FROM payment WHERE bill_id = ?", sale.billId),
                "the original keeps its type",
            )
            assertTrue(db.sql.long("SELECT count(*) FROM bill WHERE deleted_bill_id = ?", sale.billId) > 0, "the storno went through")
        }
}
