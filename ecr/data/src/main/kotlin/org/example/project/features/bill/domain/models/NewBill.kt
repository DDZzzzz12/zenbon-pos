package org.example.project.features.bill.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.money.Decimal
import java.util.UUID

/**
 * A `bill` row to insert: unsigned (`PENDING`), rebooking nothing, in no Z-Bon. Money is written at the column scale
 * (4). A Storno Beleg names its original in [deletedBillId], the operator's text in [deletingReason] and its category
 * in [stornoReason]; a sale leaves the three null. [terminalId] is the till that signs it, which the PENDING sweeper
 * reads to rebuild the signing client. Only accounting's till clearing bill sets [clearsSalesInvoiceId] (the sales
 * invoice whose receivable it settles); every ecr bill leaves it null.
 */
data class NewBill(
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
    val isTraining: Boolean,
    val terminalId: Long?,
    val deletedBillId: Long? = null,
    val deletingReason: String? = null,
    val stornoReason: StornoReason? = null,
    val clearsSalesInvoiceId: Long? = null,
)
