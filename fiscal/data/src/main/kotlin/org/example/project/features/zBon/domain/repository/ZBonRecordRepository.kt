package org.example.project.features.zBon.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.zBon.domain.models.NewZBon
import org.example.project.features.zBon.domain.models.NewZBonStammTerminal
import org.example.project.features.zBon.domain.models.ZBonKassenStammdaten
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.features.zBon.domain.models.ZBonStammTerminalRecord
import org.example.project.features.zBon.domain.models.ZBonStammdaten
import org.example.project.features.zBon.domain.models.ZBonTotals

/**
 * The `zbon` rows (the closings) and their `zbon_stamm_terminals` snapshot rows. Returns records, never entities.
 * Never opens a transaction: every call runs in the caller's.
 *
 * Reads keep the entity code's filters and order. Where the entity read had no order, or ordered by a column that
 * can tie, the id breaks the tie: ascending for "the first", descending after a descending sort.
 */
interface ZBonRecordRepository {
    /** Inserts [z] with every amount and count zero; @return the new closing's id. */
    fun insert(z: NewZBon): Long

    /** Writes [totals] onto closing [id] and no other column; @return whether the row exists. */
    fun setTotals(
        id: Long,
        totals: ZBonTotals,
    ): Boolean

    fun findById(id: Long): ZBonRecord?

    /** Every closing of every shop, in id order. */
    fun all(): List<ZBonRecord>

    /** The closing with the highest id, any shop: the one whose `end_time` starts the next period. */
    fun latestById(): ZBonRecord?

    /** The latest-created closing, any shop (`created_at` descending, then id descending). */
    fun latestByCreatedAt(): ZBonRecord?

    /** The highest `zbon_nummer` of shop [shopId], or null while it has none. */
    fun maxNummerOfShop(shopId: Long): Long?

    /** The closing numbered [nummer], any shop; the lowest id if several shops have one. */
    fun byNummer(nummer: Long): ZBonRecord?

    /** The lowest-id closing of shop [shopId] that ends strictly after [start]: a period overlapping a new one. */
    fun firstOverlapping(
        shopId: Long,
        start: LocalDateTime,
    ): ZBonRecord?

    /** The closings, any shop, ending in [start]..[end] (both inclusive), `start_time` descending then id descending. */
    fun endedBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<ZBonRecord>

    /** The [limit] latest-created closings, any shop, `created_at` descending then id descending. */
    fun recent(limit: Int): List<ZBonRecord>

    /**
     * The closings, any shop, whose period overlaps [start]..[end] (`start_time ≤ end` and `end_time ≥ start`, both
     * inclusive), `start_time` descending then id descending. A closing that started before the window is included.
     */
    fun overlappingDays(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<ZBonRecord>

    /** The ids, ascending, of shop [shopId]'s closings with no shop Stammdaten snapshot (`stamm_name` null). */
    fun withoutStammdaten(shopId: Long): List<Long>

    /**
     * Writes [s] onto those of closings [ids] that still have no shop Stammdaten snapshot; a closing that has one is
     * never touched. @return how many closings were written.
     */
    fun fillStammdaten(
        ids: List<Long>,
        s: ZBonStammdaten,
    ): Int

    /** The ids, ascending, of shop [shopId]'s closings with no cash-register snapshot (`stamm_kasse_snapshot_at` null). */
    fun withoutKassenStammdatenOfShop(shopId: Long): List<Long>

    /** Every closing, any shop, with no cash-register snapshot, in id order; each record carries its shop. */
    fun withoutKassenStammdaten(): List<ZBonRecord>

    /**
     * Writes [k] onto those of closings [ids] that still have no cash-register snapshot; a closing that has one is never
     * touched. The snapshot's terminals are separate rows ([insertStammTerminals]). @return how many closings were
     * written.
     */
    fun fillKassenStammdaten(
        ids: List<Long>,
        k: ZBonKassenStammdaten,
    ): Int

    /** Inserts [rows] as closing [zBonId]'s snapshot terminals, in list order. */
    fun insertStammTerminals(
        zBonId: Long,
        rows: List<NewZBonStammTerminal>,
    )

    /** Closing [zBonId]'s snapshot terminals, in id order. */
    fun stammTerminalsOf(zBonId: Long): List<ZBonStammTerminalRecord>

    /** Deletes closing [zBonId]'s snapshot terminals; @return how many were deleted. */
    fun deleteStammTerminals(zBonId: Long): Int

    /**
     * The closings, any shop, created in [start] (inclusive) to [endExclusive] (exclusive), by `zbon_nummer` then id: the
     * closings a DSFinV-K export covers. The number order is load-bearing: the export attributes a Vorgang on a shared
     * boundary instant to the first covering closing in this list.
     */
    fun createdIn(
        start: LocalDateTime,
        endExclusive: LocalDateTime,
    ): List<ZBonRecord>

    /** The closings, any shop, ending in [start] (inclusive) to [endExclusive] (exclusive), by `start_time` then id. */
    fun closedIn(
        start: LocalDateTime,
        endExclusive: LocalDateTime,
    ): List<ZBonRecord>

    /** The closing, any shop, that ended last strictly before [before]; on an `end_time` tie the highest id. */
    fun lastClosedBefore(before: LocalDateTime): ZBonRecord?

    /** The closings among [ids] that exist, keyed by id (keys ascending). */
    fun findByIds(ids: Collection<Long>): Map<Long, ZBonRecord>
}
