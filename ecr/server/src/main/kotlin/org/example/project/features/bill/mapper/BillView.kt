package org.example.project.features.bill.mapper

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.features.order.mapper.OrderLineView
import java.math.BigDecimal
import java.util.UUID

/**
 * What the bill DTOs ([toResponseDto], [toSummaryDto]) read of one bill, whichever source it comes from: a `Bill`
 * entity ([toBillView]) or its records ([BillViews]). Money is held at the column scale (4).
 *
 * [lines] are what the bill shows: a Storno Beleg shows its original's lines ([deletedBillId]); [hasVoucherItem] is
 * read from the bill's own lines. [payments] are the bill's own payment rows and [refunds] the payments a Storno
 * refunded onto it ([BillPaymentView.billId] is then the original). [redeems] are the voucher redemptions of the own
 * payments. The table's number, location type and flags come from the session's table. [firstOrderTime] and
 * [firstOrderTseTransactionId] are the session's first order (earliest `order_time`, ties by id), null without orders.
 * Every child list is ordered by id.
 */
data class BillView(
    val id: Long,
    val billNumber: String,
    val employeeId: UUID,
    val employeeNumber: String,
    val tipRecipient: TipRecipient,
    val tableSessionId: Long,
    val tableNumber: String,
    val locationTypeName: String,
    val locationTypeEnglishName: String,
    val locationTypeChineseName: String,
    val isVirtualTable: Boolean,
    val isTakeawayTable: Boolean,
    val billAmount: BigDecimal,
    val discountAmount: BigDecimal,
    val promotionAmount: BigDecimal,
    val paidAmount: BigDecimal,
    val tips: BigDecimal,
    val startTime: LocalDateTime,
    val endTime: LocalDateTime,
    val deletingReason: String?,
    val deletedBillId: Long?,
    val deletedBillNumber: String?,
    val stornoReason: StornoReason?,
    val zbonId: Long?,
    val tseTransactionId: Long?,
    val isTraining: Boolean,
    val clearsSalesInvoiceId: Long?,
    val lines: List<OrderLineView>,
    val hasVoucherItem: Boolean,
    val vatRows: List<BillVatRowView>,
    val payments: List<BillPaymentView>,
    val refunds: List<BillPaymentView>,
    val promotions: List<BillPromotionView>,
    val redeems: List<BillRedeemView>,
    val firstOrderTime: LocalDateTime?,
    val firstOrderTseTransactionId: Long?,
)
