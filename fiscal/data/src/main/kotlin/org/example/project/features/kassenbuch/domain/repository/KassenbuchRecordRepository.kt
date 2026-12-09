package org.example.project.features.kassenbuch.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryFilter
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchLineItemRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchLinkSummaryRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchSigningBook
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchEntry
import java.math.BigDecimal

/**
 * Kassenbuch entries (`kassenbuch_header`) and their lines (`kassenbuch_line_item`) as records, and their writes: a new
 * entry with its lines, the TSE signing outcome, the document link, the Z-Bon report link and a Kassensturz's lock.
 * Every member is non-suspend and runs on the caller's transaction; none opens one.
 *
 * Lists that can share one `created_at` (transfer legs, a Z-Bon sweep, a Storno pair) are ordered by id within it,
 * so every read is deterministic. Id lists of any length are accepted: they are read in bounded chunks.
 */
interface KassenbuchRecordRepository {
    /** Entry [id], or null when there is none. */
    fun findHeader(id: Long): KassenbuchHeaderRecord?

    /** The entries among [ids] that exist, keyed by id. */
    fun findHeaders(ids: Collection<Long>): Map<Long, KassenbuchHeaderRecord>

    /** The lines of each of [headerIds] that has any, each list in line-id order (the order they were written). */
    fun linesOf(headerIds: Collection<Long>): Map<Long, List<KassenbuchLineItemRecord>>

    /** The shop's entries [filter] selects, newest `created_at` first, then id descending. */
    fun entriesCreatedBetween(filter: KassenbuchEntryFilter): List<KassenbuchHeaderRecord>

    /**
     * Up to [limit] of the shop's entries whose `beleg_nr` or `belegtext`, lower-cased, contains [term], newest
     * `created_at` first, then id descending. [term] is the operator's text as typed: the repository
     * lower-cases it and adds the `%` on both sides (a `%` or `_` in it stays a wildcard). [cashBookIds] as in
     * [KassenbuchEntryFilter]. The JVM SQLite driver replaces `lower()` with a Unicode-aware one, so
     * an upper-case non-ASCII letter in the stored text (`Ü`) matches its lower-case form on every engine.
     */
    fun search(
        shopId: Long,
        term: String,
        cashBookIds: List<Long>?,
        limit: Int,
    ): List<KassenbuchHeaderRecord>

    /** Up to [limit] of the shop's entries, newest id first; in book [cashBookId] only, or all books when null. */
    fun recent(
        shopId: Long,
        cashBookId: Long?,
        limit: Int,
    ): List<KassenbuchHeaderRecord>

    /**
     * The `current_balance` of the newest (highest-id) entry of the shop in book [cashBookId], or ZERO when it has
     * none. A book of another shop reads as ZERO.
     */
    fun currentBalance(
        shopId: Long,
        cashBookId: Long,
    ): BigDecimal

    /** The `current_balance` of the highest-id entry of book [cashBookId] created before [at], or ZERO. */
    fun balanceBefore(
        at: LocalDateTime,
        cashBookId: Long,
    ): BigDecimal

    /** The entries of book [cashBookId] created in [[start], [end]), by `created_at`, then id. */
    fun entriesInWindow(
        start: LocalDateTime,
        end: LocalDateTime,
        cashBookId: Long,
    ): List<KassenbuchHeaderRecord>

    /** How many entries of any book and shop created in [[start], [end]) have no linked document. */
    fun countUndocumentedInWindow(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Int

    /** True when a REVERSAL entry corrects entry [headerId]. */
    fun hasReversal(headerId: Long): Boolean

    /** Every entry correcting entry [headerId] (reversal and re-entry), by id. */
    fun correctionsOf(headerId: Long): List<KassenbuchHeaderRecord>

    /** The entry ids sharing each of [transferIds], by id; a transfer id no entry carries is absent. */
    fun transferLegIds(transferIds: Collection<String>): Map<String, List<Long>>

    /** True when book [cashBookId] holds any entry. */
    fun hasEntriesInBook(cashBookId: Long): Boolean

    /** True when book [cashBookId] holds an entry no close has locked yet. */
    fun hasUnlockedEntriesInBook(cashBookId: Long): Boolean

    /** True when any entry, on any book of any shop, is not locked by a close yet. */
    fun hasUnlockedEntries(): Boolean

    /** True when an entry on a fiscal book (`cash_book.is_fiscal`), any shop, is not locked by a close yet. */
    fun hasUnlockedFiscalEntries(): Boolean

    /** The book of the lowest-id entry no close has locked yet, any shop, or null when every entry is locked. */
    fun firstUnlockedBookId(): Long?

    /** The earliest `created_at` of book [cashBookId], or null when it has no entry. */
    fun earliestCreatedAtInBook(cashBookId: Long): LocalDateTime?

    /** The earliest `created_at` of an entry no close has locked yet, any book of any shop, or null when none is open. */
    fun earliestUnlockedCreatedAt(): LocalDateTime?

    /** The highest-id locked entry among the books [bookIds], or null when none of them holds one. */
    fun lastLockedInBooks(bookIds: Collection<Long>): KassenbuchHeaderRecord?

    /** The entry linking each of [documentIds] that is linked, keyed by document id (`linked_document_id` is unique). */
    fun linkSummaries(documentIds: Collection<Long>): Map<Long, KassenbuchLinkSummaryRecord>

    /** The documents among [documentIds] that an entry links. */
    fun linkedAmong(documentIds: Collection<Long>): Set<Long>

    /** The cash book of entry [headerId], or null when no such entry exists. */
    fun bookOf(headerId: Long): KassenbuchSigningBook?

    /**
     * Stamps [status] on entry [headerId] and links [tseTransactionId]. A null [tseTransactionId] leaves the link as
     * it is (an attempt without a transaction never clears one). False when no such entry exists.
     */
    fun recordSigning(
        headerId: Long,
        tseTransactionId: Long?,
        status: TseSigningStatus,
    ): Boolean

    /**
     * Links document [documentId] to entry [headerId], replacing any link it had: a plain write with no guard, as the
     * Z-Bon report link has always been written. False when no such entry exists.
     */
    fun setLinkedDocument(
        headerId: Long,
        documentId: Long,
    ): Boolean

    /**
     * Every `beleg_nr` of book [cashBookId] in the month [prefix] (`yyyy-MM`): those starting with [prefix] and a `-`,
     * in no particular order. The next number is taken from them by `KassenbuchBelegNumbers.next`, never by a text
     * `MAX`.
     */
    fun belegNrsInSeries(
        cashBookId: Long,
        prefix: String,
    ): List<String>

    /**
     * The `current_balance` of the newest (highest-id) entry of book [cashBookId], whatever shop booked it, or ZERO:
     * the balance a new entry of the book chains off. Unlike [currentBalance] there is no shop predicate.
     */
    fun lastBalanceInBook(cashBookId: Long): BigDecimal

    /**
     * Inserts [entry] into book [cashBookId] with its lines and returns the new header's id. `total_amount` is the sum
     * of the lines, `current_balance` is [openingBalance] plus that sum; the lines are numbered from 0 in order, each
     * `sub_balance` running from [openingBalance]. `tse_signing_status` is the entry's, `created_at` is [createdAt];
     * amounts are stored at the column scale. [NewKassenbuchEntry.cashBookId] is ignored: [cashBookId] is the resolved
     * book. Every reference is written as given (the writer resolves unknown ones to NULL first).
     */
    fun insertEntry(
        entry: NewKassenbuchEntry,
        cashBookId: Long,
        openingBalance: BigDecimal,
        createdAt: LocalDateTime,
    ): Long

    /** The entry linking document [documentId], or null (`linked_document_id` is unique). */
    fun headerLinkedTo(documentId: Long): Long?

    /** Clears the document link of entry [headerId]; false when no such entry exists. */
    fun clearLinkedDocument(headerId: Long): Boolean

    /**
     * Locks every unlocked entry of book [cashBookId] created before [createdBefore], and entry [alsoHeaderId] of that
     * book whatever its `created_at` (a Kassensturz's own difference entry). Never touches another book. Returns how
     * many entries it locked.
     */
    fun lockUnlockedInBook(
        cashBookId: Long,
        createdBefore: LocalDateTime,
        alsoHeaderId: Long?,
    ): Int

    /** The two legs of transfer [transferId], by id (a reversal carries a transfer id of its own). */
    fun findByTransferId(transferId: String): List<KassenbuchHeaderRecord>

    /** True when entry [id] exists. */
    fun headerExists(id: Long): Boolean

    /** The ids of the entries closing [zBonId] swept or booked (`zbon_id`), ascending. */
    fun idsOfZBon(zBonId: Long): List<Long>

    /** The ids of the entries any of the closings [zBonIds] swept or booked, ascending; read in chunks. */
    fun idsOfZBons(zBonIds: Collection<Long>): List<Long>

    /** The entries of the books [bookIds] no close has locked yet, in id order: the set a Z-Bon closing sweeps. */
    fun unsweptInBooks(bookIds: Collection<Long>): List<KassenbuchHeaderRecord>

    /**
     * Locks the entries [ids] into closing [zBonId]: `is_locked` becomes TRUE, and `zbon_id` becomes [zBonId] where it
     * is still NULL (an entry that already names a closing keeps it). Returns the rows changed (repeated ids count once).
     */
    fun sweepIntoZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int

    /** How many entries of the books [bookIds] no close has locked yet: the Z-Bon sweep's post-condition. */
    fun countUnlockedInBooks(bookIds: Collection<Long>): Int

    /**
     * The DSFinV-K export's candidate entries, any shop and book: those attributed to one of the closings [zBonIds]
     * (`zbon_id`), plus those created in [windowStart]..[windowEnd] (`created_at`, both ends inclusive), each once, in id
     * order. A candidate admitted by the window may name another closing: which of them the export keeps (its
     * attribution rule) is the caller's.
     */
    fun exportCandidates(
        zBonIds: Collection<Long>,
        windowStart: LocalDateTime,
        windowEnd: LocalDateTime,
    ): List<KassenbuchHeaderRecord>
}
