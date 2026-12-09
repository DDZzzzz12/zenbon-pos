package org.example.project.features.zBon.data.service

import org.example.project.features.bill.domain.repository.BillPromotionRepository
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.order.domain.repository.CancellationRepository
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.zBon.domain.repository.ZBonSummaryRepository

/**
 * The rows the Z-Bon closing opens, reads, writes and stamps as records, grouped so `ZBonServiceImpl` takes them as
 * one parameter: the `zbon` row ([opening]), its summary tables, and the ecr rows (bills, items, products, promotions,
 * cancellations, orders, vouchers, redemptions and completed table sessions) it attributes to the closing through
 * their `zbon_id`, and the VAT rates its aggregate Kassenbuch entry names.
 */
class ZBonClosingRows(
    val opening: ZBonOpening,
    val summaries: ZBonSummaryRepository,
    val bills: BillRepository,
    val orderItems: OrderItemRepository,
    val products: ProductRepository,
    val promotions: BillPromotionRepository,
    val cancellations: CancellationRepository,
    val orders: OrderRepository,
    val vouchers: VoucherRepository,
    val redeems: VoucherRedeemRepository,
    val sessions: TableSessionRepository,
    val vats: VatRepository,
) {
    /**
     * The Pfand split (spec 2026-07-09 §2.1) of the closing's active bills [activeBillIds]: their billed items, with
     * the items' products read in one batch, by VAT rate. The closing's and its forecast's one read.
     */
    fun pfandByRate(activeBillIds: List<Long>): Map<String, ZBonPfandAggregator.PfandTotals> {
        val billedItems = if (activeBillIds.isEmpty()) emptyList() else orderItems.byBills(activeBillIds)
        val billedProducts = if (billedItems.isEmpty()) emptyMap() else products.findByIds(billedItems.map { it.productId }.distinct())
        return ZBonPfandAggregator.aggregate(billedItems, billedProducts)
    }
}
