package org.example.project.testutils.seed.fiscal

import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.kassenbuch.data.service.KassenbuchEntryWriter
import org.example.project.features.kassenbuch.domain.KassenbuchEntryDrafts
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.seed.decimalOrNull
import java.math.BigDecimal
import java.util.UUID

// `testutils.TestKassenbuchEntries` on [TestSeed] (step 5 S4d): Kassenbuch entries through the production
// `KassenbuchEntryWriter`, written PENDING (the column default), each in its own write transaction.

/** One entry of shop [shopId] booked by [employeeId] (`TestKassenbuchEntries.createEntry`); its header id. */
fun TestSeed.kassenbuchEntry(
    shopId: Long,
    employeeId: UUID,
    headerData: KassenbuchDto.KassenbuchData,
    lineItemsData: List<KassenbuchDto.LineItemData>,
    status: TseSigningStatus = TseSigningStatus.PENDING,
): Long =
    write {
        repository<KassenbuchEntryWriter>().create(KassenbuchEntryDrafts.of(shopId, employeeId, headerData, lineItemsData, status)).id
    }

/** The writer's next Beleg-Nr of book [cashBookId] (the shop's fiscal book when null) (`getNextBelegNr`). */
fun TestSeed.nextBelegNr(
    shopId: Long,
    cashBookId: Long? = null,
): String =
    write {
        val book = cashBookId ?: repository<CashBookRecordRepository>().fiscalBookFor(shopId).id
        repository<KassenbuchEntryWriter>().nextBelegNr(book)
    }

/**
 * `TestKassenbuchEntries.getCurrentBalance`: the balance of the last entry of book [cashBookId] in shop [shopId], ZERO
 * when the book has none (scoped by shop and book both). The fiscal book when [cashBookId] is null.
 */
fun TestSeed.currentBalance(
    sql: TestSql,
    shopId: Long,
    cashBookId: Long? = null,
): BigDecimal {
    val book = cashBookId ?: fiscalBook(shopId).id
    return sql
        .rows("SELECT current_balance FROM kassenbuch_header WHERE shop_id = ? AND cash_book_id = ? ORDER BY id DESC LIMIT 1", shopId, book)
        .firstOrNull()
        ?.decimalOrNull("current_balance") ?: BigDecimal.ZERO
}
