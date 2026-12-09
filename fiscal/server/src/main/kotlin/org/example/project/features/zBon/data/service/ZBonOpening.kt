package org.example.project.features.zBon.data.service

import kotlinx.datetime.LocalDateTime
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.zBon.domain.KassenStammdatenSnapshot
import org.example.project.features.zBon.domain.StammdatenSnapshot
import org.example.project.features.zBon.domain.ZBonPeriodOverlapException
import org.example.project.features.zBon.domain.ZBonPeriods
import org.example.project.features.zBon.domain.models.NewZBon
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID

/**
 * Opens a closing's `zbon` row: its period ([ZBonPeriods]), its gapless number and both Stammdaten snapshots. The
 * amounts are inserted as zero; the closing sets them once it has read its bills. Runs in the caller's transaction.
 */
class ZBonOpening(
    private val sessions: TableSessionRepository,
    private val kassenbuch: KassenbuchRecordRepository,
    /** The closings, the Kassenmeldung config and the terminals the cash-register snapshot reads. */
    private val kassen: KassenStammdatenSnapshot.Sources,
) {
    /**
     * Inserts the next closing of [shop], taken by [employeeId], and returns it as stored with `end_time` and
     * `created_at` as the clock gave them beside it ([OpenedZBon]).
     *
     * [boundAt] is the closing's booking instant (`PrerenderedClosing.Binding.bookingInstant`), which re-derives and
     * binds the closing's Eigenbelege forecast. It is required here, the closing's first insert, so that the forecast
     * is bound before any row is written: a supersession then rolls back with nothing burned (lead ruling 6, (A″)).
     * [BoundInstant]'s constructor is internal, so only the binding makes one in production; tests seed with the
     * `@TestOnlyApi` [BoundInstant.unbound].
     * The row's own times are read from the clock below, as base read them.
     *
     * - The period starts at [ZBonPeriods.startOf]; a period overlapping a stored closing of the shop is refused.
     * - `zbon_nummer` is the shop's highest number plus one, computed in this transaction, so a rolled-back attempt
     *   recomputes the same number („aufsteigend, fortlaufend", audit H5).
     * - The shop Stammdaten (DSFinV-K Tz. 3.2, audit KABS-2) and the cash-register Stammdaten with the terminals
     *   (round-7 C3) are snapshotted at insert, per row and never as a column default (KABS-1), so a later edit of the
     *   shop, the Kassenmeldung or a terminal cannot rewrite an already-delivered closing.
     *
     * The clock is read three times, in this order: `end_time` (the closing replaces it at the sweep), `created_at`
     * and `stamm_kasse_snapshot_at`.
     *
     * @throws ZBonPeriodOverlapException when the period overlaps a stored closing of the shop.
     */
    fun open(
        employeeId: UUID,
        shop: ShopInfoRecord,
        @Suppress("UNUSED_PARAMETER") boundAt: BoundInstant,
    ): OpenedZBon {
        val zBons = kassen.zBons
        val startTime = periodStartOf(shop.shopId)

        val endTime = currentTimeStamp()
        val createdAt = currentTimeStamp()
        val zbonNummer = nextNummer(shop.shopId)
        val stammdaten = StammdatenSnapshot.of(shop)
        val kassenStammdaten = KassenStammdatenSnapshot.kassenFor(shop.shopId, kassen.config, currentTimeStamp())

        val id =
            zBons.insert(
                NewZBon(
                    shopInfoId = shop.shopId,
                    employeeId = employeeId,
                    startTime = startTime,
                    endTime = endTime,
                    createdAt = createdAt,
                    zbonNummer = zbonNummer,
                    stammdaten = stammdaten,
                    kassenStammdaten = kassenStammdaten,
                ),
            )
        zBons.insertStammTerminals(id, KassenStammdatenSnapshot.terminalRows(kassen.terminals))
        val stored = checkNotNull(zBons.findById(id)) { "closing $id is missing right after its insert" }
        return OpenedZBon(stored = stored, endTime = endTime, createdAt = createdAt)
    }

    /**
     * The period start of shop [shopId]'s next closing ([ZBonPeriods.startOf]); refuses a period overlapping a stored
     * closing of the shop. Read-only: [open] and the closing's forecast of its Eigenbelege share it.
     *
     * @throws ZBonPeriodOverlapException when the period overlaps a stored closing of the shop.
     */
    fun periodStartOf(shopId: Long): LocalDateTime {
        val startTime = ZBonPeriods.startOf(kassen.zBons, sessions, kassenbuch)
        ZBonPeriods.requireNoOverlap(kassen.zBons, shopId, startTime)
        return startTime
    }

    /** Shop [shopId]'s next `zbon_nummer`: its highest plus one. Read-only: [open] and the closing's forecast share it. */
    fun nextNummer(shopId: Long): Long = (kassen.zBons.maxNummerOfShop(shopId) ?: 0L) + 1
}
