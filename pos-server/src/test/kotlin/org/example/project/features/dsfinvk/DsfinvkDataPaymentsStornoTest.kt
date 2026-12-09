package org.example.project.features.dsfinvk

import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkBills
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.tableSession
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * Pins the DSFinV-K `datapayment.csv` (Bonkopf_Zahlarten) tender lines for the STORNO path.
 *
 * A storno reverse bill (`deletedBill != null`) carries no payment rows of its own — the
 * refunded tender lives on the source payments (`refundedBillId` -> reverse bill). DSFinV-K
 * Tz. 4.2.x represents a Belegstorno via `BON_STORNO=1` + inverted amounts, so the reverse
 * Beleg must carry the NEGATED tender lines. Previously the exporter queried the reverse
 * bill's own (empty) rows and emitted nothing, leaving a fully-reversed sale with a positive
 * card tender and no offsetting line — the payment-vs-revenue mismatch a Kassennachschau probes.
 */
@Tag("testdb")
@DisplayName("DSFinV-K datapayment.csv — storno tender lines")
class DsfinvkDataPaymentsStornoTest {
    private lateinit var db: FiscalTestDb

    private val service by lazy { db.seed.dsfinvkExportService() }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    @Test
    fun `reverse bill emits negated tender, original stays positive`() =
        run {
            val admin = db.seed.admin()
            val tws = db.seed.tableSession("DPS1")
            val card = db.seed.paymentType(name = "Card", isCash = false)
            val now = currentTimeStamp()

            val originalBill =
                db.fiscal.bill(
                    employeeId = admin.id,
                    tableSessionId = tws.sessionId,
                    billNumber = "DPS-ORIG-1",
                    billAmount = BigDecimal("30.00"),
                    paidAmount = BigDecimal("30.00"),
                    tips = BigDecimal.ZERO,
                    startTime = now,
                    endTime = now,
                )
            val reverseBill =
                db.fiscal.bill(
                    employeeId = admin.id,
                    tableSessionId = tws.sessionId,
                    billNumber = "DPS-REV-1",
                    billAmount = BigDecimal("-30.00"),
                    paidAmount = BigDecimal("-30.00"),
                    tips = BigDecimal.ZERO,
                    deletedBillId = originalBill,
                    startTime = now,
                    endTime = now,
                )
            db.fiscal.payment(
                billId = originalBill,
                paymentTypeId = card.id,
                amount = BigDecimal("30.00"),
                currency = "EUR",
                paymentStatus = PaymentStatus.REFUNDED,
                paymentTime = now,
                refundedBillId = reverseBill,
            )

            val rows =
                service.generateDataPayments(
                    bills = db.seed.dsfinvkBills(listOf(originalBill, reverseBill)),
                    zBons = emptyList<ZBonRecord>(),
                    cashRegisterId = "SN-1",
                )

            // BON_ID is namespaced per source (audit finding C5): bills use the "B-" prefix.
            val originalRows = rows.filter { it.bonId == "B-$originalBill" }
            val reverseRows = rows.filter { it.bonId == "B-$reverseBill" }

            assertEquals(1, originalRows.size, "original sale Beleg should emit exactly one tender line")
            // ZAHLWAEH_* stay empty for base-currency EUR tenders (Anhang E p. 91, BKOPF-8).
            assertEquals(null, originalRows.single().zahlwaehBetrag)
            assertEquals("30.00", originalRows.single().basiswaehBetrag)

            assertEquals(1, reverseRows.size, "storno Beleg must emit exactly one negating tender line")
            assertEquals(null, reverseRows.single().zahlwaehBetrag)
            assertEquals("-30.00", reverseRows.single().basiswaehBetrag)
            assertEquals("Card", reverseRows.single().zahlartName)
        }

    @Test
    fun `non-storno bill still emits positive tender`() =
        run {
            val admin = db.seed.admin()
            val tws = db.seed.tableSession("DPS2")
            val cash = db.seed.paymentType(name = "Cash", isCash = true)
            val now = currentTimeStamp()

            val bill =
                db.fiscal.bill(
                    employeeId = admin.id,
                    tableSessionId = tws.sessionId,
                    billNumber = "DPS-PLAIN-1",
                    billAmount = BigDecimal("12.50"),
                    paidAmount = BigDecimal("12.50"),
                    tips = BigDecimal.ZERO,
                    startTime = now,
                    endTime = now,
                )
            db.fiscal.payment(
                billId = bill,
                paymentTypeId = cash.id,
                amount = BigDecimal("12.50"),
                currency = "EUR",
                paymentStatus = PaymentStatus.COMPLETED,
                paymentTime = now,
            )

            val rows =
                service.generateDataPayments(
                    bills = db.seed.dsfinvkBills(listOf(bill)),
                    zBons = emptyList<ZBonRecord>(),
                    cashRegisterId = "SN-1",
                )

            assertEquals(1, rows.size)
            assertEquals("12.50", rows.single().basiswaehBetrag)
        }
}
