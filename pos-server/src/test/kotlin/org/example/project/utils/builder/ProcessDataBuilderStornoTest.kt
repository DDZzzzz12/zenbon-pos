package org.example.project.utils.builder

import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.tse.BonType
import org.example.project.features.bill.mapper.forStorno
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.billRow
import org.example.project.testutils.seed.fiscal.paymentRow
import org.example.project.testutils.seed.sales.billRepositories
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Characterization tests pinning the Kassenbeleg-V1 processData strings emitted for a
 * bill STORNO. The storno path (`BillServiceImpl.deleteBill`) signs the reversal as
 * `BonType.BELEG` with negated amounts (DSFinV-K Tz. 4.2.1/4.2.2 — `AVBelegstorno` cannot be
 * used with TSE) and passes the original bill's positive payment rows with `refundedBillId`
 * stamped, so the sign of every tender must come from that flag — NOT from the (positive)
 * amount. A Kassennachschau checks that a signed storno receipt represents a refund with the
 * correct (negative) sign.
 *
 * This differs from the payment-change (Zahlartwechsel) path, where the sign is carried
 * natively by negative payment amounts and `refundedBillId` is null — see
 * [ProcessDataBuilderPaymentChangeTest].
 *
 * On TestDb since step 5 S4j: the two bills and the refunded payments are rows (a chosen shape), and the Beleg is
 * built as the live Storno builds it, `buildKassenbeleg(KassenbelegInput.forStorno(records))`, instead of through the
 * entity overload of `ProcessDataBuilder.build`; the original has no VAT rows and no tip, as before.
 */
@Tag("testdb")
@DisplayName("ProcessDataBuilder — storno processData")
class ProcessDataBuilderStornoTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    /** Builds the storno processData for the given (isCash, currency, positiveAmount) tenders. */
    private fun buildStornoProcessData(tenders: List<Triple<Boolean, String, String>>): String {
        val seed = db.seed
        val admin = seed.admin()
        val tws = seed.tableWithSession("PDBS1")
        val now = currentTimeStamp()

        fun newBill(number: String): Long =
            seed.billRow(employeeId = admin.id, sessionId = tws.sessionId, billNumber = number, billAmount = "0", startTime = now)
        val reverseBill = newBill("PDBS-REV-1")
        val originalBill = newBill("PDBS-ORIG-1")
        tenders.forEachIndexed { typeIdx, (isCash, currency, amount) ->
            val type = seed.paymentType(name = "PDBS-T$typeIdx", isCash = isCash)
            seed.paymentRow(
                billId = originalBill,
                paymentTypeId = type.id,
                amount = amount,
                paymentTime = now,
                status = PaymentStatus.REFUNDED.name,
                extra = listOf("currency" to currency, "refunded_bill_id" to reverseBill),
            )
        }
        val repositories = seed.billRepositories()
        return seed.read {
            ProcessDataBuilder.buildKassenbeleg(
                KassenbelegInput.forStorno(
                    original = repositories.bills.findRecord(originalBill)!!,
                    originalVatTotals = emptyList(),
                    reverseVat = emptyList(),
                    refunded = repositories.payments.byBill(originalBill),
                ),
            )
        }
    }

    @Test
    fun `card (Unbar) storno signs the tender negative`() {
        val processData = buildStornoProcessData(listOf(Triple(false, "EUR", "30.00")))
        assertEquals("${BonType.BELEG}^0.00_0.00_0.00_0.00_0.00^-30.00:Unbar", processData)
    }

    @Test
    fun `mixed cash and card storno signs both tenders negative`() {
        val processData =
            buildStornoProcessData(
                listOf(Triple(true, "EUR", "20.00"), Triple(false, "EUR", "30.00")),
            )
        assertEquals(
            "${BonType.BELEG}^0.00_0.00_0.00_0.00_0.00^-20.00:Bar_-30.00:Unbar",
            processData,
        )
    }

    @Test
    fun `foreign-currency cash storno signs the tender negative`() {
        val processData = buildStornoProcessData(listOf(Triple(true, "USD", "30.00")))
        assertEquals("${BonType.BELEG}^0.00_0.00_0.00_0.00_0.00^-30.00:Bar:USD", processData)
    }

    @Test
    fun `foreign-currency card storno signs the tender negative`() {
        val processData = buildStornoProcessData(listOf(Triple(false, "USD", "30.00")))
        assertEquals("${BonType.BELEG}^0.00_0.00_0.00_0.00_0.00^-30.00:Unbar:USD", processData)
    }
}
