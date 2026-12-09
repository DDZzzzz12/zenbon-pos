package org.example.project.testutils.seed.zbon

import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.zBon.data.repository.EmployeeTipPayoutRepositoryImpl
import org.example.project.features.zBon.domain.models.EmployeeTipPayoutRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed

// The Z-Bon tests' reads on TestDb (step 5 S4m): what they read through the `ZBon`, `KassenbuchHeader`, `CashBook` and
// `EmployeeTipPayoutTable` fixtures on H2, through the production record repositories instead.

/** Every closing, by id (`ZBon.all()`). */
fun TestSeed.zBons(): List<ZBonRecord> = read { repository<ZBonRecordRepository>().all() }.sortedBy { it.id }

/** Closing [id] as stored (`ZBon.findById`). */
fun TestSeed.zBon(id: Long): ZBonRecord = read { repository<ZBonRecordRepository>().findById(id) } ?: error("no closing $id")

/** Cash book [id] (`CashBook.findById`). */
fun TestSeed.cashBookById(id: Long): CashBookRecord = read { repository<CashBookRecordRepository>().findById(id) } ?: error("no cash book $id")

/** The headers swept into closing [zBonId], by id (`KassenbuchHeader.find { zBonId eq … }`). */
fun TestSeed.headersOfZBon(zBonId: Long): List<KassenbuchHeaderRecord> =
    read {
        val records = repository<KassenbuchRecordRepository>()
        records.findHeaders(records.idsOfZBon(zBonId)).values.sortedBy { it.id }
    }

/** The tip-payout rows of closing [zBonId] (`EmployeeTipPayoutTable … where zBonId eq …`). */
fun TestSeed.tipPayoutsOf(zBonId: Long): List<EmployeeTipPayoutRecord> = read { EmployeeTipPayoutRepositoryImpl(repository()).ofClosing(zBonId) }

/** Every document id (`DocumentTable.selectAll()`). */
fun TestDbScope.documentIds(): Set<Long> = sql.longs("SELECT id FROM documents").toSet()

/** The ids of the headers matching the SQL condition [where] (over `kassenbuch_header`), ascending. */
fun TestDbScope.headerIdsWhere(
    where: String,
    vararg params: Any?,
): List<Long> = sql.longs("SELECT id FROM kassenbuch_header WHERE $where ORDER BY id", *params)

/** The headers matching [where], by id. */
fun TestDbScope.headersWhere(
    where: String,
    vararg params: Any?,
): List<KassenbuchHeaderRecord> {
    val ids = headerIdsWhere(where, *params)
    return seed.read { seed.repository<KassenbuchRecordRepository>().findHeaders(ids) }.values.sortedBy { it.id }
}
