package org.example.project.features.bill.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.bill.data.service.BillNumberAllocator
import org.example.project.features.bill.domain.models.BillOwnLinks
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.models.BillSearchFilter
import org.example.project.features.bill.domain.models.NewBill
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.money.Decimal
import org.example.project.utils.readInChunks
import org.example.project.utils.toBigDecimal
import org.example.project.utils.writeInChunks
import java.math.BigDecimal
import java.util.UUID
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * Implementation of BillRepository: every read and write runs on [engine] through the shared queries (`Bill.sq`), on the
 * caller's transaction. Never opens a transaction; exceptions propagate naturally to the service layer.
 */
class BillRepositoryImpl(
    private val engine: DatabaseEngine,
    private val numbers: BillNumberAllocator = BillNumberAllocator(BillNumberSequenceRepositoryImpl(engine), engine),
) : BillRepository {
    private val queries = EcrDatabases.create(engine.driver).billQueries

    override fun findRecord(id: Long): BillRecord? = queries.selectById(id, ::record).executeAsOneOrNull()

    override fun byNumber(number: String): BillRecord? = queries.selectByNumber(number, ::record).executeAsOneOrNull()

    override fun byIds(ids: Collection<Long>): List<BillRecord> =
        ids.readInChunks { chunk -> queries.selectByIds(chunk, ::record).executeAsList() }.sortedBy { it.id }

    override fun bySession(sessionId: Long): List<BillRecord> = queries.selectBySession(sessionId, ::record).executeAsList()

    override fun insert(bill: NewBill): Long {
        queries.insert(
            billNumber = bill.billNumber,
            employeeId = bill.employeeId.toKotlinUuid(),
            tipRecipient = bill.tipRecipient.name,
            tableSessionId = bill.tableSessionId,
            billAmount = bill.billAmount,
            discountAmount = bill.discountAmount,
            promotionAmount = bill.promotionAmount,
            paidAmount = bill.paidAmount,
            tips = bill.tips,
            startTime = bill.startTime,
            endTime = bill.endTime,
            isTraining = bill.isTraining,
            terminalId = bill.terminalId,
            deletedBillId = bill.deletedBillId,
            deletingReason = bill.deletingReason,
            stornoReason = bill.stornoReason?.name,
            clearsSalesInvoiceId = bill.clearsSalesInvoiceId,
        )
        return engine.sql.lastInsertId()
    }

    override fun setTotals(
        id: Long,
        discount: Decimal,
        promotion: Decimal,
        paid: Decimal,
        endTime: LocalDateTime,
    ): Boolean = queries.setTotals(discountAmount = discount, promotionAmount = promotion, paidAmount = paid, endTime = endTime, id = id).value == 1L

    override fun recordSigning(
        id: Long,
        tseTransactionId: Long?,
        status: TseSigningStatus,
    ): Boolean {
        val rows =
            if (tseTransactionId == null) {
                queries.recordSigningStatus(status = status.name, id = id)
            } else {
                queries.recordSigningLinked(tseTransactionId = tseTransactionId, status = status.name, id = id)
            }
        return rows.value == 1L
    }

    override fun markReversed(
        id: Long,
        reason: String,
    ): Boolean = queries.markReversed(reason = reason, id = id).value == 1L

    override fun setRebooks(
        id: Long,
        originalId: Long,
    ): Boolean = queries.setRebooks(originalId = originalId, id = id).value == 1L

    @Suppress("LongParameterList") // the column list of a bill row
    private fun record(
        id: Long,
        billNumber: String,
        employeeId: Uuid,
        tipRecipient: String,
        tableSessionId: Long,
        billAmount: Decimal,
        discountAmount: Decimal,
        promotionAmount: Decimal,
        paidAmount: Decimal,
        tips: Decimal,
        startTime: LocalDateTime,
        endTime: LocalDateTime,
        deletingReason: String?,
        deletedBillId: Long?,
        stornoReason: String?,
        rebooksBillId: Long?,
        zbonId: Long?,
        tseTransactionId: Long?,
        tseSigningStatus: String,
        isTraining: Boolean,
        terminalId: Long?,
        clearsSalesInvoiceId: Long?,
    ) = BillRecord(
        id = id,
        billNumber = billNumber,
        employeeId = employeeId.toJavaUuid(),
        tipRecipient = TipRecipient.valueOf(tipRecipient),
        tableSessionId = tableSessionId,
        billAmount = billAmount,
        discountAmount = discountAmount,
        promotionAmount = promotionAmount,
        paidAmount = paidAmount,
        tips = tips,
        startTime = startTime,
        endTime = endTime,
        deletingReason = deletingReason,
        deletedBillId = deletedBillId,
        stornoReason = stornoReason?.let(StornoReason::valueOf),
        rebooksBillId = rebooksBillId,
        zbonId = zbonId,
        tseTransactionId = tseTransactionId,
        tseSigningStatus = TseSigningStatus.valueOf(tseSigningStatus),
        isTraining = isTraining,
        terminalId = terminalId,
        clearsSalesInvoiceId = clearsSalesInvoiceId,
    )

    override fun search(filter: BillSearchFilter): List<BillRecord> {
        val amountBounded = filter.minAmount != null || filter.maxAmount != null
        if (!amountBounded) return if (filter.limit == null && filter.offset == 0L) filtered(filter) else page(filter)
        val matches = filtered(filter).filter { it.paidAmount.toBigDecimal().isWithin(filter.minAmount, filter.maxAmount) }
        return matches
            .asSequence()
            .drop(filter.offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            .take(filter.limit ?: Int.MAX_VALUE)
            .toList()
    }

    private fun filtered(filter: BillSearchFilter): List<BillRecord> =
        queries
            .searchFiltered(
                includeTraining = filter.includeTraining,
                includeDeleted = filter.includeDeleted,
                anyEmployee = filter.employeeId == null,
                // Ignored while the flag is set; the placeholders only fill the non-null parameters.
                employeeId = (filter.employeeId ?: NO_EMPLOYEE).toKotlinUuid(),
                anySession = filter.tableSessionId == null,
                tableSessionId = filter.tableSessionId ?: NO_SESSION,
                startDate = filter.start,
                endDate = filter.end,
                tipRecipient = filter.tipRecipient?.name,
                mapper = ::record,
            ).executeAsList()

    private fun page(filter: BillSearchFilter): List<BillRecord> =
        queries
            .page(
                includeTraining = filter.includeTraining,
                includeDeleted = filter.includeDeleted,
                anyEmployee = filter.employeeId == null,
                employeeId = (filter.employeeId ?: NO_EMPLOYEE).toKotlinUuid(),
                anySession = filter.tableSessionId == null,
                tableSessionId = filter.tableSessionId ?: NO_SESSION,
                startDate = filter.start,
                endDate = filter.end,
                tipRecipient = filter.tipRecipient?.name,
                limit = (filter.limit ?: Int.MAX_VALUE).toLong(),
                offset = filter.offset,
                mapper = ::record,
            ).executeAsList()

    /** Inclusive on both ends; a null bound is open. Compares numerically ([BigDecimal.compareTo]), never as text. */
    private fun BigDecimal.isWithin(
        min: BigDecimal?,
        max: BigDecimal?,
    ): Boolean = (min == null || this >= min) && (max == null || this <= max)

    override fun byTseTransactionNumber(transactionNumber: Long): BillRecord? =
        queries.byTseTransactionNumber(transactionNumber, ::record).executeAsList().singleOrNull()

    override fun ownLinks(ids: Collection<Long>): List<BillOwnLinks> = ids.readInChunks { chunk -> ownLinksOf(chunk) }.sortedBy { it.id }

    private fun ownLinksOf(ids: List<Long>): List<BillOwnLinks> =
        queries
            .ownLinks(ids) { id, deletedBillId, rebooksBillId, clearsSalesInvoiceId, deletingReason, stornoReason ->
                BillOwnLinks(
                    id = id,
                    deletedBillId = deletedBillId,
                    rebooksBillId = rebooksBillId,
                    clearsSalesInvoiceId = clearsSalesInvoiceId,
                    deletingReason = deletingReason,
                    stornoReason = stornoReason?.let(StornoReason::valueOf),
                )
            }.executeAsList()

    override fun reversalsOf(ids: Collection<Long>): Map<Long, BillDto.BillLinkDto> =
        ids
            .readInChunks { chunk -> queries.reversals(chunk).executeAsList() }
            .associate { checkNotNull(it.deleted_bill_id) to BillDto.BillLinkDto(it.id, it.bill_number) }

    override fun rebookedByOf(ids: Collection<Long>): Map<Long, BillDto.BillLinkDto> =
        ids
            .readInChunks { chunk -> queries.rebookedBy(chunk).executeAsList() }
            .associate { checkNotNull(it.rebooks_bill_id) to BillDto.BillLinkDto(it.id, it.bill_number) }

    override fun numbersOf(ids: Collection<Long>): Map<Long, String> =
        ids.readInChunks { chunk -> queries.numbers(chunk).executeAsList() }.associate {
            it.id to it.bill_number
        }

    override fun existsClosedBillsBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Boolean = queries.existsClosedBetween(start, end).executeAsOneOrNull() != null

    override fun countOpenInWindow(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Int = queries.countOpenInWindow(start, end).executeAsOne().toInt()

    override fun countUnsignedTseInWindow(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Int = queries.countUnsignedTseInWindow(start, end, SIGNED_STATUSES).executeAsOne().toInt()

    override fun strandedPendingSales(before: LocalDateTime): List<Long> = queries.selectStrandedPendingSales(before).executeAsList()

    override fun hasPendingSigningOnTerminal(terminalId: Long): Boolean = queries.selectPendingOnTerminal(terminalId).executeAsOneOrNull() != null

    /**
     * Issues the next Kassenbeleg number, `RE-yyMMdd-N`, on the caller's write transaction: [numbers]'s
     * [BillNumberAllocator.next], which increments the month's counter row first and seeds the month inline when its
     * row is missing. A bill that rolls back returns its number.
     */
    override fun generatedBillNumber(): String = numbers.next()

    override fun unclosedSince(start: LocalDateTime?): List<BillRecord> = queries.selectUnclosedSince(start, ::record).executeAsList()

    override fun hasUnclosedSince(start: LocalDateTime?): Boolean = queries.selectAnyUnclosedSince(start).executeAsOneOrNull() != null

    override fun byZBons(zBonIds: Collection<Long>): List<BillRecord> =
        zBonIds.readInChunks { chunk -> queries.selectByZBons(chunk, ::record).executeAsList() }.sortedBy { it.id }

    override fun stampZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int = ids.writeInChunks { chunk -> queries.stampZBon(zBonId = zBonId, ids = chunk).value }

    private companion object {
        /**
         * The statuses [countUnsignedTseInWindow] treats as signed. M8: CANCELLED is not among them — a Beleg whose
         * Nachsignierung an operator deliberately abandoned carries no TSE signature (§146a AO) and must be visible while
         * the period is being closed. DISABLED and SIMULATION are configuration states of the whole installation, not
         * per-Vorgang decisions; counting them would mark every Beleg of a TSE-less setup.
         */
        val SIGNED_STATUSES: List<String> =
            listOf(TseSigningStatus.SIGNED, TseSigningStatus.DISABLED, TseSigningStatus.SIMULATION).map { it.name }

        /** Fills the employee parameter of a search without an employee filter; never matched. */
        val NO_EMPLOYEE: UUID = UUID(0L, 0L)

        /** Fills the session parameter of a search without a session filter; never matched. */
        const val NO_SESSION = 0L
    }
}
