package org.example.project.utils

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.money.Decimal
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The record form of [BillVatRowExpectation] on hand-built records: a sale carries rows, a clearing none, a Storno as its
 * original.
 */
class BillVatRowExpectationRecordTest {
    private val sale = bill(id = 1)
    private val clearing = bill(id = 2, clearsSalesInvoiceId = 7)
    private val bills = listOf(sale, clearing).associateBy { it.id }
    private val originalOf: (BillRecord) -> BillRecord = { bills.getValue(checkNotNull(it.deletedBillId)) }

    @Test
    fun `a sale requires VAT rows`() = assertTrue(BillVatRowExpectation.requiresVatRows(sale, originalOf))

    @Test
    fun `a clearing requires none`() = assertFalse(BillVatRowExpectation.requiresVatRows(clearing, originalOf))

    @Test
    fun `a Storno of a sale requires rows`() = assertTrue(BillVatRowExpectation.requiresVatRows(bill(id = 3, deletedBillId = 1), originalOf))

    @Test
    fun `a Storno of a clearing requires none`() = assertFalse(BillVatRowExpectation.requiresVatRows(bill(id = 4, deletedBillId = 2), originalOf))

    private fun bill(
        id: Long,
        deletedBillId: Long? = null,
        clearsSalesInvoiceId: Long? = null,
    ): BillRecord {
        val at = LocalDateTime(2026, 11, 18, 12, 0)
        val zero = Decimal.parse("0")
        return BillRecord(
            id = id,
            billNumber = "B-$id",
            employeeId = UUID(0, 1),
            tipRecipient = TipRecipient.EMPLOYEE,
            tableSessionId = 1,
            billAmount = zero,
            discountAmount = zero,
            promotionAmount = zero,
            paidAmount = zero,
            tips = zero,
            startTime = at,
            endTime = at,
            deletingReason = null,
            deletedBillId = deletedBillId,
            stornoReason = null,
            rebooksBillId = null,
            zbonId = null,
            tseTransactionId = null,
            tseSigningStatus = TseSigningStatus.entries.first(),
            isTraining = false,
            terminalId = null,
            clearsSalesInvoiceId = clearsSalesInvoiceId,
        )
    }
}
