package org.example.project.features.bill.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.bill.domain.models.BillPromotionRecord
import org.example.project.features.bill.domain.models.ClosingPromotionRow
import org.example.project.features.bill.domain.models.NewBillPromotion
import org.example.project.features.bill.domain.repository.BillPromotionRepository
import org.example.project.money.Decimal
import org.example.project.utils.readInChunks
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [BillPromotionRepository] on any [DatabaseEngine] through the shared queries (`BillPromotion.sq`). Never opens a
 * transaction; the calling service owns it.
 */
class BillPromotionRepositoryImpl(
    private val engine: DatabaseEngine,
) : BillPromotionRepository {
    private val queries = EcrDatabases.create(engine.driver).billPromotionQueries

    override fun byBill(billId: Long): List<BillPromotionRecord> = queries.selectByBill(billId, ::record).executeAsList()

    override fun byBills(ids: Collection<Long>): Map<Long, List<BillPromotionRecord>> {
        if (ids.isEmpty()) return emptyMap()
        val rows = ids.readInChunks { chunk -> queries.selectByBills(chunk, ::record).executeAsList() }.groupBy { it.billId }
        return ids.associateWith { rows[it].orEmpty() }
    }

    override fun ofClosing(zBonId: Long): List<ClosingPromotionRow> = queries.selectOfClosing(zBonId, ::ClosingPromotionRow).executeAsList()

    override fun insert(p: NewBillPromotion): Long {
        queries.insert(
            billId = p.billId,
            promotionId = p.promotionId,
            orderItemId = p.orderItemId,
            deductedAmount = p.deductedAmount,
            appliedBy = p.appliedBy.toKotlinUuid(),
            appliedAt = p.appliedAt,
        )
        return engine.sql.lastInsertId()
    }

    override fun setDeducted(
        id: Long,
        amount: Decimal,
    ): Boolean = queries.setDeducted(deductedAmount = amount, id = id).value == 1L

    @Suppress("LongParameterList") // the column list of a bill_promotion row with its promotion's name
    private fun record(
        id: Long,
        billId: Long,
        promotionId: Long,
        promotionName: String,
        orderItemId: Long?,
        deductedAmount: Decimal,
        appliedBy: Uuid,
        appliedAt: LocalDateTime,
    ) = BillPromotionRecord(
        id = id,
        billId = billId,
        promotionId = promotionId,
        promotionName = promotionName,
        orderItemId = orderItemId,
        deductedAmount = deductedAmount,
        appliedBy = appliedBy.toJavaUuid(),
        appliedAt = appliedAt,
    )
}
