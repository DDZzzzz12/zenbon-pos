package org.example.project.features.voucher.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.voucher.domain.models.NewVoucherRedeem
import org.example.project.features.voucher.domain.models.VoucherRedeemRecord
import org.example.project.features.voucher.domain.models.VoucherRedemptionHistoryRow
import org.example.project.features.voucher.domain.models.VoucherRedemptionRow
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.money.Decimal
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.readInChunks
import org.example.project.utils.writeInChunks
import java.util.UUID

/**
 * [VoucherRedeemRepository] on any [DatabaseEngine] (SQLite or PostgreSQL):
 * one set of queries (`VoucherRedeem.sq`). Never opens a transaction; the calling service owns it.
 * [now] stamps the redemption [create] inserts.
 */
class VoucherRedeemRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : VoucherRedeemRepository {
    private val queries = EcrDatabases.create(engine.driver).voucherRedeemQueries

    override fun history(voucherId: Long): List<VoucherRedemptionHistoryRow> =
        queries
            .selectHistory(voucherId) { id, amount, redeemedAt, billNumber, employeeId ->
                VoucherRedemptionHistoryRow(id, amount, redeemedAt, billNumber, UUID.fromString(employeeId))
            }.executeAsList()

    override fun redeemedBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<VoucherRedemptionRow> =
        queries
            .selectRedeemedBetween(start, end) { id, number, amount, redeemedAt, original, remaining, billNumber, employeeId, reversedBy, reason ->
                VoucherRedemptionRow(
                    id = id,
                    voucherNumber = number,
                    redeemAmount = amount,
                    redeemedAt = redeemedAt,
                    originalValue = original,
                    remainingValue = remaining,
                    billNumber = billNumber,
                    employeeId = UUID.fromString(employeeId),
                    reversedByBillNumber = reversedBy,
                    reversalReason = reason,
                )
            }.executeAsList()

    override fun create(redeem: NewVoucherRedeem): VoucherRedeemRecord {
        queries.insert(
            voucher_id = redeem.voucherId,
            payment_id = redeem.paymentId,
            redeem_amount = redeem.redeemAmount,
            redeemed_at = now(),
            voucher_type = redeem.voucherType.name,
            voucher_number = redeem.voucherNumber,
        )
        val id = engine.sql.lastInsertId()
        return checkNotNull(findById(id)) { "Voucher redemption $id vanished after its insert" }
    }

    override fun byPaymentIds(paymentIds: Collection<Long>): Map<Long, VoucherRedeemRecord> {
        // Ordered by payment, then id: the first row of each payment is its lowest-id redemption. A payment's rows
        // all fall in its own chunk.
        return paymentIds
            .readInChunks { chunk -> queries.selectByPaymentIds(chunk, ::toRecord).executeAsList() }
            .groupBy { it.paymentId }
            .mapValues { (_, redemptions) -> redemptions.first() }
    }

    override fun allByPaymentIds(paymentIds: Collection<Long>): Map<Long, List<VoucherRedeemRecord>> =
        // Ordered by payment, then id; a payment's rows all fall in its own chunk.
        paymentIds
            .readInChunks { chunk -> queries.selectByPaymentIds(chunk, ::toRecord).executeAsList() }
            .groupBy { it.paymentId }

    override fun markReversed(
        ids: Collection<Long>,
        reversedByBillId: Long,
    ): Int {
        if (ids.isEmpty()) return 0
        return queries.markReversed(reversedByBillId = reversedByBillId, ids = ids.distinct()).value.toInt()
    }

    private fun findById(id: Long): VoucherRedeemRecord? = queries.selectById(id, ::toRecord).executeAsOneOrNull()

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        voucherId: Long?,
        paymentId: Long,
        redeemAmount: Decimal,
        redeemedAt: LocalDateTime,
        voucherType: String,
        voucherNumber: String,
        zBonId: Long?,
        reversedByBillId: Long?,
    ) = VoucherRedeemRecord(
        id = id,
        voucherId = voucherId,
        paymentId = paymentId,
        redeemAmount = redeemAmount,
        redeemedAt = redeemedAt,
        voucherType = VoucherSourceType.valueOf(voucherType),
        voucherNumber = voucherNumber,
        zBonId = zBonId,
        reversedByBillId = reversedByBillId,
    )

    override fun standingUnclosedIdsIn(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<Long> = queries.selectStandingUnclosedIdsIn(start, end).executeAsList()

    override fun stampZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int = ids.writeInChunks { chunk -> queries.stampZBon(zBonId = zBonId, ids = chunk).value }

    override fun byZBon(zBonId: Long): List<VoucherRedeemRecord> = queries.selectByZBon(zBonId, ::toRecord).executeAsList()

    override fun reversedByBills(billIds: Collection<Long>): Map<Long, List<VoucherRedeemRecord>> {
        if (billIds.isEmpty()) return emptyMap()
        val rows =
            billIds
                .readInChunks { chunk -> queries.selectReversedByBills(chunk, ::toRecord).executeAsList() }
                .sortedBy { it.id }
                .groupBy { it.reversedByBillId }
        return billIds.distinct().associateWith { rows[it].orEmpty() }
    }
}
