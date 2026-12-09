package org.example.project.features.salesinvoice.data.service

import org.example.project.core.domain.enums.bill.BillKind
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.repository.BillPromotionRepository
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.repository.BillVatDetailRepository
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
import org.example.project.features.salesinvoice.domain.service.BillInvoiceFacts
import org.example.project.features.salesinvoice.domain.service.BillInvoiceLineFact
import org.example.project.features.salesinvoice.domain.service.BillInvoicePromotionFact
import org.example.project.features.salesinvoice.domain.service.BillInvoiceSource
import org.example.project.features.salesinvoice.domain.service.BillInvoiceVatFact
import org.example.project.features.salesinvoice.domain.service.toInvoiceSeller
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal

/**
 * [BillInvoiceSource] over ecr's record repositories (`:ecr-data` interfaces, implemented in `:ecr-server` and
 * injected by Koin), in the caller's transaction. The only accounting class that imports ecr's bill, order-item,
 * VAT, promotion and payment symbols on the read side; the fiscal TSE block comes through [tse]. Money crosses from
 * ecr as `Decimal` and is converted to [BigDecimal] here, keeping its scale (4; VAT fractions 4).
 *
 * Children are read in id order: the lines (as before), the promotions (as before) and the VAT rows (before: the
 * lazy entity collection, heap order on Postgres — recorded).
 */
@Suppress("LongParameterList")
class BillInvoiceSourceImpl(
    private val bills: BillRepository,
    private val orderItems: OrderItemRepository,
    private val vatDetails: BillVatDetailRepository,
    private val promotions: BillPromotionRepository,
    private val payments: PaymentRepository,
    private val tse: BillTseSnapshotReader,
    private val invoices: SalesInvoiceRecordRepository,
    private val shops: ShopInfoRepository,
) : BillInvoiceSource {
    override fun gather(billId: Long): BillInvoiceFacts? {
        val bill = bills.findRecord(billId) ?: return null
        val shop = shops.first() ?: return null

        return BillInvoiceFacts(
            billId = billId,
            billNumber = bill.billNumber,
            billAmount = bill.billAmount.toBigDecimal(),
            paidAt = bill.endTime,
            kind = bill.kind(),
            // A Storno bill carries the reason too; only the ORIGINAL is "cancelled" (BillRelationLoader).
            isCancelled = bill.deletingReason != null && bill.deletedBillId == null,
            isTraining = bill.isTraining,
            hasLiveInvoice = invoices.liveForBill(billId) != null,
            lines =
                orderItems
                    .byBills(listOf(billId))
                    .sortedBy { it.id }
                    .map {
                        BillInvoiceLineFact(
                            orderItemId = it.id,
                            itemName = it.productName,
                            grossAmount = it.finalPrice.toBigDecimal(),
                            vatRateFraction = it.vatRate.toBigDecimal(),
                            vatId = it.vatId,
                        )
                    },
            vatRows =
                vatDetails.byBill(billId).map {
                    BillInvoiceVatFact(
                        vatRateFraction = it.vatRate.toBigDecimal(),
                        netAmount = it.netAmount.toBigDecimal(),
                        vatAmount = it.vatAmount.toBigDecimal(),
                        totalAmount = it.totalAmount.toBigDecimal(),
                        vatId = it.vatId,
                    )
                },
            // Only an OWNER tip is in the VAT rows; an EMPLOYEE tip never is (no VAT row).
            ownerTip = if (bill.tipRecipient == TipRecipient.OWNER) bill.tips.toBigDecimal() else BigDecimal.ZERO,
            promotionAmount = bill.promotionAmount.toBigDecimal(),
            // What the bill STORED it deducted, in the order it applied them — never re-evaluated.
            promotions =
                promotions.byBill(billId).map {
                    BillInvoicePromotionFact(
                        billPromotionId = it.id,
                        name = it.promotionName,
                        deductedAmount = it.deductedAmount.toBigDecimal(),
                        orderItemId = it.orderItemId,
                    )
                },
            tse = bill.tseTransactionId?.let(tse::draftBlock),
            seller = shop.toInvoiceSeller(),
        )
    }

    override fun receivableTender(billId: Long): BigDecimal =
        payments
            .byBill(billId)
            .filter { it.paymentStatus == PaymentStatus.COMPLETED && it.createsReceivable }
            .fold(BigDecimal.ZERO) { acc, payment -> acc + payment.amount.toBigDecimal() }

    override fun billNumber(billId: Long): String? = bills.findRecord(billId)?.billNumber

    override fun tseQrPayload(
        billId: Long,
        expectedTanr: Long?,
    ): String? {
        val transactionId = bills.findRecord(billId)?.tseTransactionId ?: return null
        return tse.qrPayload(transactionId, expectedTanr)
    }

    override fun exists(billId: Long): Boolean = bills.findRecord(billId) != null

    /** Read off the bill's own foreign-key columns — no related row is loaded to classify it. */
    private fun BillRecord.kind(): BillKind =
        BillKind.of(
            reversesBill = deletedBillId != null,
            rebooksBill = rebooksBillId != null,
            clearsInvoice = clearsSalesInvoiceId != null,
        )
}
