package org.example.project.features.zBon.domain

import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository

/**
 * The single definition of "there is business open since the last Kassenabschluss".
 *
 * Extracted rather than copied. It is consumed by callers with opposite polarity:
 *
 *  * `ZBonServiceImpl.createReport` refuses to create a closing when there is NOTHING open
 *    (nothing to close), and
 *  * `ShopInfoServiceImpl.updateShopInfo` (through `FiscalShopIdentityGuard`) refuses to change the
 *    Stammdaten while there IS something open — DSFinV-K Tz. 3.2 (p.23): „Werden Änderungen an den …
 *    Stammdaten vorgenommen, ist zuvor automatisch ein Abschluss zu erstellen" (audit KABS-2).
 *
 * Two copies of this predicate would drift, and drift here means the two rules stop describing the
 * same boundary — a window in which a shop edit is accepted for turnover that a later closing then
 * exports under the new identity.
 *
 * Every member reads records in the caller's transaction and opens none.
 */
class OpenBusinessCheck(
    private val bills: BillRepository,
    private val records: KassenbuchRecordRepository,
    private val books: CashBookRecordRepository,
    private val zBons: ZBonRecordRepository,
) {
    /**
     * `true` when at least one bill **or Kassenbuch entry in [scope]** has not yet been assigned
     * to a Kassenabschluss.
     *
     * `scope` is required, with no default — a default would let a future caller silently pick up
     * the wrong scope on a fiscal path. See [CashScope] for what each value means and why both
     * callers need a different one.
     */
    fun hasOpenBusiness(scope: CashScope): Boolean = hasOpenBills() || hasOpenKassenbuchEntries(scope)

    /**
     * The book of the lowest-id unlocked entry, or `null` when everything is closed.
     *
     * Exists so a blocked Stammdaten edit can name WHICH book is blocking, instead of a generic
     * "close your books first" when e.g. the register itself was closed an hour ago and it is the
     * Tresor holding things up.
     *
     * Always scans **all** books, mirroring [CashScope.ALL_BOOKS] — naming the blocking book is
     * only useful to the [CashScope.ALL_BOOKS] caller (`ShopInfoServiceImpl`); the
     * [CashScope.FISCAL_ONLY] caller (`ZBonServiceImpl`) does not call this.
     */
    fun blockingBook(): CashBookRecord? = records.firstUnlockedBookId()?.let { books.findById(it) }

    /**
     * Scoped to bills started after the previous closing's `endTime`, mirroring how a closing
     * collects its bills: a bill left unassigned from BEFORE that boundary is a data defect for
     * the repair endpoint to resolve, not open business that a new closing would sweep up.
     *
     * The previous closing is the one with the highest `zbon_nummer` of any shop, the lowest id on a
     * tie (`maxByOrNull` keeps the first maximum of the id-ordered list).
     */
    private fun hasOpenBills(): Boolean {
        val previousEnd = zBons.all().maxByOrNull { it.zbonNummer }?.endTime
        return bills.hasUnclosedSince(previousEnd)
    }

    /**
     * Round-7 C9. A Kassenbuch Vorgang — Privateinlage, Barausgabe, Geldtransit, Kassendifferenz —
     * is recorded cash movement under the Stammdaten identity in force when it was booked, exactly
     * as a bill is. Reasoning only over bills let a shop that had booked nothing but Kassenbuch
     * entries since its last closing rewrite its fiscal identity with no Kassenabschluss, and that
     * turnover then exported under the new identity (Tz. 3.2, p.23).
     *
     * **`isLocked`, not `zBonId`.** `isLocked` is written unconditionally by the sweep, while
     * `zBon` is written only `if (header.zBon == null)`, so `isLocked` is the stricter and safer
     * of the two; it is also the flag the closing asserts as its own post-condition (it rejects if
     * any unlocked entry survives). The closing's sweep and a book's Kassensturz are the only
     * writers that set it.
     *
     * That post-condition is also why this arm needs **no time window**, unlike the bill arm
     * above: a closing that commits leaves no unlocked entry on the books it sweeps, so an unlocked
     * entry there is younger than the last closing. The closing takes `CASH_LEDGER` before its
     * REPEATABLE READ snapshot, and every Kassenbuch writer takes it first, so no entry can commit
     * unseen inside the closing's snapshot. A time window would only age genuinely unswept cash
     * movement out of the predicate, which is exactly C9 reopening.
     *
     * The bill arm needs its explicit window because an unassigned pre-boundary bill IS reachable
     * there, and counting one as open business would deadlock both callers — permanently blocking
     * shop edits behind a closing that can never sweep it.
     *
     * **The `scope` parameter** (added when cash books stopped being singular). `ALL_BOOKS` keeps
     * exactly the predicate above — every unlocked entry, on any book. `FISCAL_ONLY` narrows to
     * entries on a fiscal book (any shop), so a Tresor entry (a safe, not an elektronisches
     * Aufzeichnungssystem) no longer satisfies a Z-Bon's "is there anything to close" question —
     * see [CashScope] for why the two callers need different scopes here.
     */
    private fun hasOpenKassenbuchEntries(scope: CashScope): Boolean =
        when (scope) {
            CashScope.ALL_BOOKS -> records.hasUnlockedEntries()
            CashScope.FISCAL_ONLY -> records.hasUnlockedFiscalEntries()
        }
}
