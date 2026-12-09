package org.example.project.features.voucher.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.voucher.VoucherInvalidationSource
import org.example.project.core.domain.enums.voucher.VoucherStatus
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.voucher.domain.models.NewVoucher
import org.example.project.features.voucher.domain.models.VoucherRecord
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.money.Decimal
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.readInChunks
import org.example.project.utils.toBigDecimal
import org.example.project.utils.writeInChunks
import java.util.UUID

/**
 * [VoucherRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set
 * of queries (`Voucher.sq`). Never opens a transaction; the calling service owns it.
 *
 * The statistics read every voucher's status and amounts and add them here with exact [Decimal]
 * arithmetic: no money is summed in SQL. [now] stamps the voucher [create] inserts and the invalidation
 * [invalidateIfUnused] writes. The balance changes only
 * through [compareAndSetBalance], whose new value the caller computes.
 */
class VoucherRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : VoucherRepository {
    private val queries = EcrDatabases.create(engine.driver).voucherQueries

    override fun findByNumber(voucherNumber: String): VoucherRecord? = queries.selectByNumber(voucherNumber, ::toRecord).executeAsOneOrNull()

    override fun active(
        limit: Int?,
        offset: Int,
    ): List<VoucherRecord> = queries.selectActive(Decimal.ZERO, pageSize(limit), offset.toLong(), ::toRecord).executeAsList()

    override fun searchByNumber(
        term: String,
        limit: Int?,
        offset: Int,
    ): List<VoucherRecord> = queries.searchByNumber("%${term.lowercase()}%", pageSize(limit), offset.toLong(), ::toRecord).executeAsList()

    override fun createdBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<VoucherRecord> = queries.selectCreatedBetween(start, end, ::toRecord).executeAsList()

    override fun statistics(): VoucherDto.VoucherStatistics {
        val rows = queries.selectStatisticsRows().executeAsList()
        // "Active" means outstanding liability: still ACTIVE *and* not yet fully redeemed. The count and
        // the remaining value use this one predicate, so they describe one set of vouchers.
        val active = rows.filter { it.status == VoucherStatus.ACTIVE.name && it.fully_redeemed_at == null }
        val invalidated = rows.filter { it.status == VoucherStatus.INVALIDATED.name }

        val issued = rows.sumOf { it.original_value }
        val remaining = active.sumOf { it.remaining_value }
        val invalidatedValue = invalidated.sumOf { it.original_value }
        val redeemed = issued - remaining - invalidatedValue

        return VoucherDto.VoucherStatistics(
            totalVouchers = rows.size.toLong(),
            activeVouchers = active.size.toLong(),
            fullyRedeemedVouchers = rows.count { it.fully_redeemed_at != null }.toLong(),
            totalValueIssued = issued.toBigDecimal().toDecimalString(),
            totalValueRedeemed = redeemed.toBigDecimal().toDecimalString(),
            totalValueRemaining = remaining.toBigDecimal().toDecimalString(),
            invalidatedVouchers = invalidated.size.toLong(),
            totalValueInvalidated = invalidatedValue.toBigDecimal().toDecimalString(),
        )
    }

    override fun findById(id: Long): VoucherRecord? = queries.selectById(id, ::toRecord).executeAsOneOrNull()

    override fun remainingValuesOf(ids: Collection<Long>): Map<Long, Decimal> =
        ids.readInChunks { chunk -> queries.selectRemainingValues(chunk).executeAsList() }.associate {
            it.id to it.remaining_value
        }

    override fun create(voucher: NewVoucher): VoucherRecord {
        queries.insert(voucher.orderItemId, voucher.voucherNumber, voucher.originalValue, voucher.originalValue, now())
        return checkNotNull(findByNumber(voucher.voucherNumber)) { "Voucher ${voucher.voucherNumber} vanished after its insert" }
    }

    override fun countCreatedBetween(
        from: LocalDateTime,
        until: LocalDateTime,
    ): Long = queries.countCreatedBetween(from, until).executeAsOne()

    override fun compareAndSetBalance(
        id: Long,
        expected: Decimal,
        remaining: Decimal,
        fullyRedeemedAt: LocalDateTime?,
    ): Boolean =
        queries
            .compareAndSetBalance(
                remaining = remaining,
                fullyRedeemedAt = fullyRedeemedAt,
                id = id,
                expected = expected,
            ).value == 1L

    override fun invalidateIfUnused(
        id: Long,
        reason: String,
        source: VoucherInvalidationSource,
    ): Boolean =
        queries
            .invalidateIfUnused(
                reason = reason,
                invalidatedAt = now(),
                source = source.name,
                zero = Decimal.ZERO,
                id = id,
            ).value == 1L

    // Chunked by item, so every voucher of an item falls in one chunk; re-sorted by item, then id, after the merge, so
    // the first row of each item is its lowest-id voucher and the keys come in item order.
    override fun byOrderItemIds(orderItemIds: Collection<Long>): Map<Long, VoucherRecord> =
        orderItemIds
            .readInChunks { chunk -> queries.selectByOrderItemIds(chunk, ::toRecord).executeAsList() }
            .sortedWith(compareBy({ it.orderItemId }, { it.id }))
            .groupBy { it.orderItemId }
            .mapValues { (_, vouchers) -> vouchers.first() }

    override fun relinkOrderItem(
        id: Long,
        orderItemId: Long,
    ): Boolean = queries.relinkOrderItem(orderItemId = orderItemId, id = id).value == 1L

    /** An unbounded page passes the largest LIMIT every engine accepts. */
    private fun pageSize(limit: Int?): Long = (limit ?: Int.MAX_VALUE).toLong()

    /** Exact [Decimal] total of [selector] over this list; zero when empty. */
    private inline fun <T> List<T>.sumOf(selector: (T) -> Decimal): Decimal = fold(Decimal.ZERO) { sum, row -> sum + selector(row) }

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        orderItemId: Long,
        voucherNumber: String,
        originalValue: Decimal,
        remainingValue: Decimal,
        createdAt: LocalDateTime,
        fullyRedeemedAt: LocalDateTime?,
        zBonId: Long?,
        status: String,
        invalidationReason: String?,
        invalidatedAt: LocalDateTime?,
        invalidationSource: String?,
        employeeId: String?,
    ) = VoucherRecord(
        id = id,
        orderItemId = orderItemId,
        voucherNumber = voucherNumber,
        originalValue = originalValue,
        remainingValue = remainingValue,
        createdAt = createdAt,
        fullyRedeemedAt = fullyRedeemedAt,
        zBonId = zBonId,
        status = VoucherStatus.valueOf(status),
        invalidationReason = invalidationReason,
        invalidatedAt = invalidatedAt,
        invalidationSource = invalidationSource?.let(VoucherInvalidationSource::valueOf),
        employeeId = employeeId?.let(UUID::fromString),
    )

    override fun unclosedIdsCreatedIn(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<Long> = queries.selectUnclosedIdsCreatedIn(start, end).executeAsList()

    override fun stampZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int = ids.writeInChunks { chunk -> queries.stampZBon(zBonId = zBonId, ids = chunk).value }

    override fun byZBon(zBonId: Long): List<VoucherRecord> = queries.selectByZBon(zBonId, ::toRecord).executeAsList()
}
