package org.example.project.features.bill.mapper

import org.example.project.features.bill.domain.models.BillPromotionRecord
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.models.BillVatDetailRecord
import org.example.project.features.bill.domain.repository.BillPromotionRepository
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.repository.BillVatDetailRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.domain.models.OrderRecord
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.features.order.mapper.OrderLineView
import org.example.project.features.order.mapper.toLineView
import org.example.project.features.payment.domain.models.PaymentRecord
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.voucher.domain.models.VoucherRedeemRecord
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.money.Decimal
import org.example.project.utils.toBigDecimal
import java.util.UUID

/**
 * Builds [BillView]s from records in batched reads: one query per table per call (per 500 ids, see
 * [org.example.project.utils.IN_LIST_CHUNK]), never one per bill (the bills, the
 * shown lines and their options, the VAT rows, the own and refunded payments, the promotions, the sessions, their
 * tables and orders, the redemptions, their vouchers' balances, the employee numbers and the originals' numbers).
 * Runs inside the caller's transaction. Equal, field by field, to the entity's [toBillView].
 */
class BillViews(
    private val bills: BillRepository,
    private val vatDetails: BillVatDetailRepository,
    private val payments: PaymentRepository,
    private val billPromotions: BillPromotionRepository,
    private val orderItems: OrderItemRepository,
    private val orders: OrderRepository,
    private val sessions: TableSessionRepository,
    private val tables: RTableRepository,
    private val employees: EmployeeRepository,
    private val redeems: VoucherRedeemRepository,
    private val vouchers: VoucherRepository,
) {
    /** The views of the bills among [ids] that exist, keyed by id. */
    fun load(ids: Collection<Long>): Map<Long, BillView> {
        if (ids.isEmpty()) return emptyMap()
        return viewsOf(bills.byIds(ids)).associateBy { it.id }
    }

    /** The views of [records], in their order. */
    fun viewsOf(records: List<BillRecord>): List<BillView> {
        if (records.isEmpty()) return emptyList()
        val ids = records.map { it.id }
        val originals = records.mapNotNull { it.deletedBillId }
        val lines = linesByBill(ids + originals)
        val vatRows = vatDetails.byBills(ids)
        val ownPayments = payments.byBills(ids)
        val refunds = payments.refundsOf(ids)
        val promotions = billPromotions.byBills(ids)
        val redemptions = redemptionsOf(ownPayments.values.flatten())
        val sessionsById = sessions.byIds(records.map { it.tableSessionId }).associateBy { it.id }
        val tablesById = tables.byIds(sessionsById.values.map { it.tableId }).associateBy { it.id }
        val firstOrders = firstOrdersOf(sessionsById.keys)
        val originalNumbers = bills.numbersOf(originals)
        val employeeNumbers =
            employees.employeeNumbersByIds((records.map { it.employeeId } + promotions.values.flatten().map { it.appliedBy }).distinct())
        return records.map { bill ->
            val session = checkNotNull(sessionsById[bill.tableSessionId]) { "bill ${bill.id} names missing session ${bill.tableSessionId}" }
            val table = checkNotNull(tablesById[session.tableId]) { "session ${session.id} names missing table ${session.tableId}" }
            val own = lines[bill.id].orEmpty()
            val firstOrder = firstOrders[session.id]
            BillView(
                id = bill.id,
                billNumber = bill.billNumber,
                employeeId = bill.employeeId,
                employeeNumber = employeeNumber(employeeNumbers, bill.employeeId, "bill ${bill.id}"),
                tipRecipient = bill.tipRecipient,
                tableSessionId = session.id,
                tableNumber = table.tableNumber,
                locationTypeName = table.locationTypeName,
                locationTypeEnglishName = table.locationTypeEnglishName,
                locationTypeChineseName = table.locationTypeChineseName,
                isVirtualTable = table.isVirtual,
                isTakeawayTable = table.isTakeaway,
                billAmount = bill.billAmount.toBigDecimal(),
                discountAmount = bill.discountAmount.toBigDecimal(),
                promotionAmount = bill.promotionAmount.toBigDecimal(),
                paidAmount = bill.paidAmount.toBigDecimal(),
                tips = bill.tips.toBigDecimal(),
                startTime = bill.startTime,
                endTime = bill.endTime,
                deletingReason = bill.deletingReason,
                deletedBillId = bill.deletedBillId,
                deletedBillNumber = bill.deletedBillId?.let { originalNumbers[it] },
                stornoReason = bill.stornoReason,
                zbonId = bill.zbonId,
                tseTransactionId = bill.tseTransactionId,
                isTraining = bill.isTraining,
                clearsSalesInvoiceId = bill.clearsSalesInvoiceId,
                lines = bill.deletedBillId?.let { lines[it].orEmpty() } ?: own,
                hasVoucherItem = own.any { it.productNumber == "VOU" },
                vatRows = vatRows[bill.id].orEmpty().map { it.toVatRowView() },
                payments = ownPayments[bill.id].orEmpty().map { it.toBillPaymentView() },
                refunds = refunds[bill.id].orEmpty().map { it.toBillPaymentView() },
                promotions = promotions[bill.id].orEmpty().map { it.toBillPromotionView(employeeNumbers) },
                redeems = ownPayments[bill.id].orEmpty().mapNotNull { redemptions[it.id] },
                firstOrderTime = firstOrder?.orderTime,
                firstOrderTseTransactionId = firstOrder?.tseTransactionId,
            )
        }
    }

    /** How many voucher redemptions the own payments of the bills among [billIds] carry (one per payment at most). */
    fun redemptionCountOf(billIds: Collection<Long>): Int =
        redeems
            .byPaymentIds(
                payments
                    .byBills(billIds)
                    .values
                    .flatten()
                    .map { it.id },
            ).size

    private fun linesByBill(billIds: Collection<Long>): Map<Long, List<OrderLineView>> {
        val records = orderItems.byBills(billIds.distinct())
        val extras = orderItems.extrasOf(records.map { it.id })
        return records.groupBy({ checkNotNull(it.billId) }, { it.toLineView(extras[it.id].orEmpty()) })
    }

    /** The first order of each session (earliest `order_time`, ties by id), as the entity's [toBillView] picks it. */
    private fun firstOrdersOf(sessionIds: Collection<Long>): Map<Long, OrderRecord> =
        orders
            .bySessions(sessionIds)
            .groupBy { it.tableSessionId }
            .mapValues { (_, list) -> list.minWith(compareBy({ it.orderTime }, { it.id })) }

    /** The redemption on each payment among [own] that has one, keyed by payment id, with its voucher's balance. */
    private fun redemptionsOf(own: List<PaymentRecord>): Map<Long, BillRedeemView> {
        val byPayment = redeems.byPaymentIds(own.map { it.id })
        val billOf = own.associate { it.id to it.billId }
        val balances = vouchers.remainingValuesOf(byPayment.values.mapNotNull { it.voucherId })
        return byPayment.mapValues { (paymentId, redeem) -> redeem.toBillRedeemView(billOf.getValue(paymentId), balances) }
    }

    private fun employeeNumber(
        numbers: Map<UUID, String>,
        id: UUID,
        owner: String,
    ): String = checkNotNull(numbers[id]) { "$owner names missing employee $id" }

    private fun BillVatDetailRecord.toVatRowView(): BillVatRowView =
        BillVatRowView(
            id = id,
            vatId = vatId,
            vatRate = vatRate.toBigDecimal(),
            vatAmount = vatAmount.toBigDecimal(),
            netAmount = netAmount.toBigDecimal(),
            totalAmount = totalAmount.toBigDecimal(),
        )

    private fun PaymentRecord.toBillPaymentView(): BillPaymentView =
        BillPaymentView(
            id = id,
            billId = billId,
            amount = amount.toBigDecimal(),
            paymentTypeId = paymentTypeId,
            paymentTypeName = paymentTypeName,
            paymentTypeEn = paymentTypeEn,
            paymentTypeCh = paymentTypeCh,
            paymentTime = paymentTime,
            paymentStatus = paymentStatus,
            createsReceivable = createsReceivable,
        )

    private fun BillPromotionRecord.toBillPromotionView(numbers: Map<UUID, String>): BillPromotionView =
        BillPromotionView(
            id = id,
            promotionId = promotionId,
            promotionName = promotionName,
            orderItemId = orderItemId,
            deductedAmount = deductedAmount.toBigDecimal(),
            appliedByNumber = employeeNumber(numbers, appliedBy, "bill promotion $id"),
            appliedAt = appliedAt,
        )

    private fun VoucherRedeemRecord.toBillRedeemView(
        billId: Long,
        balances: Map<Long, Decimal>,
    ): BillRedeemView =
        BillRedeemView(
            id = id,
            voucherNumber = voucherNumber,
            voucherSource = voucherType,
            redeemAmount = redeemAmount.toBigDecimal(),
            remainingValue = voucherId?.let { balances[it] }?.toBigDecimal(),
            redeemedAt = redeemedAt,
            billId = billId,
            paymentId = paymentId,
        )
}
