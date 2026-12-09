package org.example.project.features.promotion.domain.repository

import org.example.project.features.promotion.domain.models.PromotionChange
import org.example.project.features.promotion.domain.models.PromotionRecord
import org.example.project.features.promotion.domain.models.PromotionUsage
import java.util.UUID

/**
 * Promotions on SQL. Methods never open a transaction: the calling service owns it, and validation
 * (the discount rules, the employee and product lookups) belongs to the service.
 */
interface PromotionRepository {
    /** Every promotion, ordered by id. */
    fun list(): List<PromotionRecord>

    /**
     * The promotions that are active and whose window contains now: `valid_from <= now` and
     * (`valid_until` open or `>= now`), both bounds inclusive; ordered by id.
     */
    fun active(): List<PromotionRecord>

    fun findById(id: Long): PromotionRecord?

    /** The promotions among [ids], keyed by id; unknown ids are left out. */
    fun findByIds(ids: Collection<Long>): Map<Long, PromotionRecord>

    /** Inserts [change] as created by [createdBy] now; an unknown target product fails on the foreign key. */
    fun create(
        change: PromotionChange,
        createdBy: UUID,
    ): PromotionRecord

    /** Writes the whole [change]; null for an unknown id. */
    fun update(
        id: Long,
        change: PromotionChange,
    ): PromotionRecord?

    /** Soft delete: the row stays for the bills that applied it. False for an unknown id. */
    fun deactivate(id: Long): Boolean

    /** Applications counted in SQL, the deducted amounts summed exactly in Kotlin. */
    fun usage(promotionId: Long): PromotionUsage
}
