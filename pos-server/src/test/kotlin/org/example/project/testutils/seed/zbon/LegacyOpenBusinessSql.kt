package org.example.project.testutils.seed.zbon

import org.example.project.features.zBon.domain.CashScope
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.seed.long

/**
 * `testutils.LegacyOpenBusinessCheck` (base's entity open-business check) in plain SQL over [sql] (step 5 S4m): the
 * independent reference `OpenBusinessCheckTest` compares the record check with on TestDb, where no entity exists. The
 * same three predicates, read off the committed rows:
 *
 * - open bills: a bill with no closing, started after the end of the closing with the highest Z-Nr (the first by id
 *   on a tie, as base's `maxByOrNull` over `ZBon.all()` found it), any bill without a closing when there is none;
 * - open Kassenbuch entries: an unlocked header, on a fiscal book only for [CashScope.FISCAL_ONLY];
 * - the blocking book: the book of the first unlocked header, by id (base took `limit(1)` of an unordered scan, which
 *   H2 answered in id order).
 */
class LegacyOpenBusinessSql(
    private val sql: TestSql,
) {
    fun hasOpenBusiness(scope: CashScope): Boolean = hasOpenBills() || hasOpenKassenbuchEntries(scope)

    /** The id and name of the first book with an unlocked entry, or null. */
    fun blockingBook(): Pair<Long, String>? =
        sql
            .rows(
                "SELECT b.id, b.name FROM kassenbuch_header h JOIN cash_book b ON b.id = h.cash_book_id " +
                    "WHERE h.is_locked = FALSE ORDER BY h.id LIMIT 1",
            ).singleOrNull()
            ?.let { (it.long("id")) to (it["name"] as String) }

    private fun hasOpenBills(): Boolean {
        val previousEnd = "(SELECT end_time FROM zbon ORDER BY zbon_nummer DESC, zbon_id ASC LIMIT 1)"
        return sql.long(
            "SELECT count(*) FROM bill WHERE zbon_id IS NULL AND ($previousEnd IS NULL OR start_time > $previousEnd)",
        ) > 0
    }

    private fun hasOpenKassenbuchEntries(scope: CashScope): Boolean {
        val fiscal =
            when (scope) {
                CashScope.ALL_BOOKS -> ""
                CashScope.FISCAL_ONLY -> " AND cash_book_id IN (SELECT id FROM cash_book WHERE is_fiscal = TRUE)"
            }
        return sql.long("SELECT count(*) FROM kassenbuch_header WHERE is_locked = FALSE$fiscal") > 0
    }
}
