package org.example.project.features.bill.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.money.Decimal
import java.util.UUID

/**
 * A `bill` row as the repository returns it; money at the column scale (4). A Storno Beleg carries the original in
 * [deletedBillId] and its category in [stornoReason]; a Zahlartwechsel's Neubuchung carries the original in
 * [rebooksBillId]. [deletingReason] is set on a stornoed original ("<Storno number> : <text>") and on the Storno
 * Beleg itself (the operator's text). [terminalId] is the till that signs it, [clearsSalesInvoiceId] the outgoing
 * invoice a clearing bill settles.
 */
data class BillRecord(
    val id: Long,
    val billNumber: String,
    val employeeId: UUID,
    val tipRecipient: TipRecipient,
    val tableSessionId: Long,
    val billAmount: Decimal,
    val discountAmount: Decimal,
    val promotionAmount: Decimal,
    val paidAmount: Decimal,
    val tips: Decimal,
    val startTime: LocalDateTime,
    val endTime: LocalDateTime,
    val deletingReason: String?,
    val deletedBillId: Long?,
    val stornoReason: StornoReason?,
    val rebooksBillId: Long?,
    val zbonId: Long?,
    val tseTransactionId: Long?,
    val tseSigningStatus: TseSigningStatus,
    val isTraining: Boolean,
    val terminalId: Long?,
    val clearsSalesInvoiceId: Long?,
)
