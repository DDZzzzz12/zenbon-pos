package org.example.project.testutils.seed.zbon

import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.db.DatabaseEngine
import org.example.project.features.promotion.data.repository.PromotionRepositoryImpl
import org.example.project.features.promotion.domain.models.PromotionChange
import org.example.project.features.table.domain.models.TableSessionRecord
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.money.Decimal
import org.example.project.testutils.seed.SeededSession
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.billRecord
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID

// The Z-Bon tests' setup rows on TestDb (step 5 S4m) that the shared helpers do not cover.

/** Session [id] as stored (`TableSession.findById`). */
fun TestSeed.session(id: Long): TableSessionRecord = read { repository<TableSessionRepository>().findById(id) } ?: error("no session $id")

/**
 * Completes the session bill [billId] was taken on and frees its table — what the H2 tests did with entity assignments
 * after a Storno re-opened the session for re-billing.
 */
fun TestSeed.freeSessionOfBill(billId: Long) {
    val sessionId = billRecord(billId).tableSessionId
    completeAndFree(SeededSession(session(sessionId).tableId, sessionId))
}

/**
 * An active, single-use, combinable FIXED_AMOUNT promotion of [amount] over the whole bill, valid from now for
 * [validForSeconds], created by [createdBy] through the production promotion repository (the H2 tests'
 * `Promotion.new`); its id.
 */
fun TestSeed.fixedBillPromotion(
    name: String,
    amount: String,
    createdBy: UUID,
    validForSeconds: Long = 60,
): Long {
    val promotions = PromotionRepositoryImpl(repository<DatabaseEngine>(), ::currentTimeStamp)
    return write {
        val now = currentTimeStamp()
        promotions
            .create(
                PromotionChange(
                    name = name,
                    description = null,
                    discountType = DiscountType.FIXED_AMOUNT,
                    discountValue = Decimal.parse(amount),
                    scope = PromotionScope.BILL_WIDE,
                    targetProductId = null,
                    isMultiUse = false,
                    combinable = true,
                    validFrom = now,
                    validUntil = now.toJavaLocalDateTime().plusSeconds(validForSeconds).toKotlinLocalDateTime(),
                    isActive = true,
                ),
                createdBy,
            ).id
    }
}
