package org.example.project.features.bill.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.bill.domain.models.BillOwnLinks
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.models.BillSearchFilter
import org.example.project.features.bill.domain.models.NewBill
import org.example.project.money.Decimal

/**
 * Repository interface for Bill data access operations.
 *
 * Defines the contract for bill database operations including CRUD operations,
 * bill search, payment tracking, and business reporting. Every method runs through the
 * database engine on the caller's transaction and reads or returns [BillRecord]s and plain
 * values. Exceptions propagate naturally to the service layer.
 */
interface BillRepository {
    /** Bill [id] as a [BillRecord] (read through the engine, on the caller's transaction), or null. */
    fun findRecord(id: Long): BillRecord?

    /** The bill numbered [number] as a [BillRecord], or null. */
    fun byNumber(number: String): BillRecord?

    /** The bills in [ids] as [BillRecord]s, by id; unknown ids are left out. */
    fun byIds(ids: Collection<Long>): List<BillRecord>

    /** The bills of table session [sessionId] as [BillRecord]s, newest close first (`end_time DESC`, ties by id descending). */
    fun bySession(sessionId: Long): List<BillRecord>

    /** Inserts [bill] (unsigned, `PENDING`) on the caller's write transaction and returns its id. A taken number violates `bill_bill_number_unique`. */
    fun insert(bill: NewBill): Long

    /** Writes bill [id]'s discount, promotion and paid totals and its close; false when there is no such bill. */
    fun setTotals(
        id: Long,
        discount: Decimal,
        promotion: Decimal,
        paid: Decimal,
        endTime: LocalDateTime,
    ): Boolean

    /**
     * Records bill [id]'s signing outcome: [status], and the signed TSE transaction [tseTransactionId] when given. A null
     * [tseTransactionId] leaves the stored link as it is. False when there is no such bill.
     */
    fun recordSigning(
        id: Long,
        tseTransactionId: Long?,
        status: TseSigningStatus,
    ): Boolean

    /** Marks bill [id] as reversed by a Storno: its `deleting_reason` becomes [reason]. False when there is no such bill. */
    fun markReversed(
        id: Long,
        reason: String,
    ): Boolean

    /** Links Neubuchung [id] to the original [originalId] it rebooks. False when there is no such bill. */
    fun setRebooks(
        id: Long,
        originalId: Long,
    ): Boolean

    /**
     * The bills matching [filter], newest close first (`end_time DESC`, ties by id descending), so consecutive pages
     * neither skip nor repeat a bill. Every criterion but the amounts runs in SQL; an amount bound is compared as a
     * number in Kotlin over the SQL-filtered rows, which are then paged in memory (a money column is never compared
     * as text). Without an amount bound the page is taken in SQL.
     */
    fun search(filter: BillSearchFilter): List<BillRecord>

    /** The bill linked to the TSE transaction numbered [transactionNumber]; null for none or for several (the number is unique per TSE only). */
    fun byTseTransactionNumber(transactionNumber: Long): BillRecord?

    /** The relation links each bill among [ids] holds itself, by id; unknown ids are left out. */
    fun ownLinks(ids: Collection<Long>): List<BillOwnLinks>

    /** The Storno Beleg of each original among [ids], keyed by the original. */
    fun reversalsOf(ids: Collection<Long>): Map<Long, BillDto.BillLinkDto>

    /** The Neubuchung of each original among [ids], keyed by the bill it rebooks. */
    fun rebookedByOf(ids: Collection<Long>): Map<Long, BillDto.BillLinkDto>

    /** The number of each bill among [ids] that exists, keyed by id. */
    fun numbersOf(ids: Collection<Long>): Map<Long, String>

    /**
     * The next Kassenbeleg number, `RE-yyMMdd-N`, drawn on the caller's write transaction from the month's counter row
     * and returned to it if the transaction rolls back (`BillNumberAllocator.next`).
     */
    fun generatedBillNumber(): String

    /**
     * Returns true if any non-training bill was closed (endTime) strictly between [start] and [end], whatever its Z-Bon,
     * Storno or signing state.
     *
     * Used by monthly-close chain-gap detection to determine whether a coverage gap
     * contains fiscally relevant transactions.
     *
     * @param start Gap start (exclusive lower bound)
     * @param end Gap end (exclusive upper bound)
     * @return true if at least one closed bill exists in the window
     */
    fun existsClosedBillsBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Boolean

    /**
     * Counts non-training bills in [start, end) whose Z-Bon is not yet assigned
     * (zBonId == null) and that have not been deleted (deletingReason == null).
     *
     * Used by the monthly-close checklist to detect bills that were recorded during
     * the period but not yet included in any Z-Bon — i.e., still "open".
     *
     * @param start Window start (inclusive)
     * @param end Window end (exclusive)
     * @return Count of open (unassigned) bills in the window
     */
    fun countOpenInWindow(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Int

    /**
     * Counts non-training bills in [start, end) whose TSE signing status is not SIGNED,
     * DISABLED or SIMULATION — meaning they carry no TSE signature. CANCELLED (an abandoned
     * Nachsignierung) counts as unsigned; Z-Bon and Storno state do not matter.
     *
     * Used by the monthly-close checklist to detect bills missing a valid TSE signature,
     * which would be a KassenSichV compliance violation.
     *
     * @param start Window start (inclusive)
     * @param end Window end (exclusive)
     * @return Count of bills without a TSE signature (pending, processing, queued, failed, cancelled, not applicable)
     */
    fun countUnsignedTseInWindow(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Int

    /**
     * The ids of the bills the pending sweeper re-drives: forward sales (no `deletedBillId`) still PENDING and linked to
     * no TSE transaction, closed strictly before [before]; by id.
     */
    fun strandedPendingSales(before: LocalDateTime): List<Long>

    /** True if terminal [terminalId] owns a bill whose signing is PENDING. */
    fun hasPendingSigningOnTerminal(terminalId: Long): Boolean

    /**
     * The bills in no Z-Bon yet (`zbon_id IS NULL`), training bills included, that started strictly after [start];
     * every such bill when [start] is null (the first closing). By id. What the closing takes into its report and
     * what the drawer derivation counts as unclosed.
     */
    fun unclosedSince(start: LocalDateTime?): List<BillRecord>

    /** Whether [unclosedSince] would return any bill, read as one row at most. */
    fun hasUnclosedSince(start: LocalDateTime?): Boolean

    /**
     * The bills the closings [zBonIds] took in (`zbon_id IN`), by id; any number of ids (the read is chunked), an empty
     * collection runs no query. What the DSFinV-K export, `/validate`, `/statistics` and the monthly close read.
     */
    fun byZBons(zBonIds: Collection<Long>): List<BillRecord>

    /** Sets `zbon_id` of exactly the bills [ids] to [zBonId] and nothing else; returns the rows changed (repeated ids count once). */
    fun stampZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int
}
