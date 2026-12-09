package org.example.project.features.zBon.domain

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import org.example.project.core.error.PosErrorCode
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.infrastructure.errors.PosException

/**
 * Where a new closing's period starts, and the refusal of a period that overlaps a stored one. Reads only, in the
 * caller's transaction.
 */
object ZBonPeriods {
    /**
     * The period start of the next closing: the `end_time` of the closing with the highest id, any shop.
     *
     * A first-ever closing starts at the beginning of the day the shop first did business. Sessions are the usual
     * source, but not the only one: a shop whose only business is a booked Kassenbuch entry (a Privateinlage, a
     * Geldtransit) must be closable too (round-7 C9 follow-up), so the fallback is the earliest unlocked entry, the rows
     * the closing is about to sweep.
     *
     * Deliberately a STRICT fallback, not min(session, entry): when a session exists this resolves exactly as it always
     * did. Taking the minimum would move the period start of a first closing on any shop that happens to hold an older
     * unlocked entry, changing fiscal output on a path that has no defect.
     *
     * @throws PosException 400 when there is neither a session nor an open entry. `OpenBusinessCheck`'s fail-fast makes
     *   that unreachable from the closing (open business implies a session or an unlocked entry); it stays a
     *   [PosException] because a bare exception on a fiscal endpoint is a 500 the operator cannot act on.
     */
    fun startOf(
        zBons: ZBonRecordRepository,
        sessions: TableSessionRepository,
        kassenbuch: KassenbuchRecordRepository,
    ): LocalDateTime {
        zBons.latestById()?.let { return it.endTime }
        val periodStart =
            sessions.first()?.startTime
                ?: kassenbuch.earliestUnlockedCreatedAt()
                ?: throw PosException(
                    PosErrorCode.VALIDATION_FAILED,
                    HttpStatusCode.BadRequest,
                    "Cannot determine the closing period: the shop has no session and no open " +
                        "Kassenbuch entry to start it from",
                )
        return periodStart.date.atTime(0, 0, 0)
    }

    /**
     * Refuses a period of shop [shopId] starting at [start] when a stored closing of that shop ends after it.
     *
     * @throws ZBonPeriodOverlapException naming the lowest-id such closing; `ZBonServiceImpl.createReport` answers it
     *   with a 409 `ZBON_PERIOD_OVERLAP` (NEW-25).
     */
    fun requireNoOverlap(
        zBons: ZBonRecordRepository,
        shopId: Long,
        start: LocalDateTime,
    ) {
        val existing = zBons.firstOverlapping(shopId, start) ?: return
        throw ZBonPeriodOverlapException(
            "Z-report already exists for overlapping period: Z-Bon ${existing.zbonNummer} ends at " +
                "${existing.endTime}, after the new period start $start",
        )
    }
}
