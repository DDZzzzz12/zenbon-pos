package org.example.project.features.promotion.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.promotion.domain.models.PromotionChange
import org.example.project.features.promotion.domain.models.PromotionRecord
import org.example.project.features.promotion.domain.models.PromotionUsage
import org.example.project.features.promotion.domain.repository.PromotionRepository
import org.example.project.money.Decimal
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.readInChunks
import java.util.UUID
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [PromotionRepository] on any [DatabaseEngine] (SQLite or PostgreSQL):
 * one set of queries (`Promotion.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] stamps `created_at` and bounds the active window. Every promotion read shares one projection,
 * so [toRecord] maps them all.
 */
class PromotionRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : PromotionRepository {
    private val queries = EcrDatabases.create(engine.driver).promotionQueries

    override fun list(): List<PromotionRecord> = queries.selectAll(::toRecord).executeAsList()

    override fun active(): List<PromotionRecord> = queries.selectActive(now = now(), mapper = ::toRecord).executeAsList()

    override fun findById(id: Long): PromotionRecord? = queries.selectById(id, ::toRecord).executeAsOneOrNull()

    override fun findByIds(ids: Collection<Long>): Map<Long, PromotionRecord> =
        ids.readInChunks { chunk -> queries.selectByIds(chunk, ::toRecord).executeAsList() }.associateBy { it.id }

    override fun create(
        change: PromotionChange,
        createdBy: UUID,
    ): PromotionRecord {
        queries.insert(
            change.name,
            change.description,
            change.discountType.name,
            change.discountValue,
            change.scope.name,
            change.targetProductId,
            change.isMultiUse,
            change.combinable,
            change.validFrom,
            change.validUntil,
            change.isActive,
            createdBy.toKotlinUuid(),
            now(),
        )
        return reread(engine.sql.lastInsertId())
    }

    override fun update(
        id: Long,
        change: PromotionChange,
    ): PromotionRecord? {
        if (findById(id) == null) return null
        queries.update(
            name = change.name,
            description = change.description,
            discountType = change.discountType.name,
            discountValue = change.discountValue,
            scope = change.scope.name,
            targetProductId = change.targetProductId,
            isMultiUse = change.isMultiUse,
            combinable = change.combinable,
            validFrom = change.validFrom,
            validUntil = change.validUntil,
            isActive = change.isActive,
            id = id,
        )
        return reread(id)
    }

    override fun deactivate(id: Long): Boolean {
        if (findById(id) == null) return false
        queries.deactivate(id)
        return true
    }

    override fun usage(promotionId: Long): PromotionUsage {
        val times = queries.countUsage(promotionId).executeAsOne()
        val total = queries.selectDeductedAmounts(promotionId).executeAsList().fold(Decimal.ZERO) { sum, amount -> sum + amount }
        return PromotionUsage(timesUsed = times, totalDeducted = total)
    }

    private fun reread(id: Long): PromotionRecord = checkNotNull(findById(id)) { "Promotion $id vanished after its write" }

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        name: String,
        description: String?,
        discountType: String,
        discountValue: Decimal,
        scope: String,
        targetProductId: Long?,
        targetProductName: String?,
        isMultiUse: Boolean,
        combinable: Boolean,
        validFrom: LocalDateTime,
        validUntil: LocalDateTime?,
        isActive: Boolean,
        createdBy: Uuid,
        createdAt: LocalDateTime,
    ) = PromotionRecord(
        id = id,
        name = name,
        description = description,
        discountType = DiscountType.valueOf(discountType),
        discountValue = discountValue,
        scope = PromotionScope.valueOf(scope),
        targetProductId = targetProductId,
        targetProductName = targetProductName,
        isMultiUse = isMultiUse,
        combinable = combinable,
        validFrom = validFrom,
        validUntil = validUntil,
        isActive = isActive,
        createdBy = createdBy.toJavaUuid(),
        createdAt = createdAt,
    )
}
