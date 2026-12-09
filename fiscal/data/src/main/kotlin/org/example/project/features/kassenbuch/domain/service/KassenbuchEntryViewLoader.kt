package org.example.project.features.kassenbuch.domain.service

import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryView
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.repository.ZBonCloseReader
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.tse.domain.repository.TseTransactionReader

/**
 * Assembles the [KassenbuchEntryView] of Kassenbuch headers with a **fixed number of queries**, whatever the number
 * of headers: one batch each for the lines, the books (own and counterparty), the corrected headers, the transfer
 * legs, the Z-Bon numbers, the TSE rows and the employee numbers, plus one read of every payment type, made only when
 * a line carries one. A batch whose id set is empty runs no query. The id batches are chunked at 500 by the
 * repositories, so past 500 distinct ids a batch costs one statement per further chunk; below that the count is the
 * same for 1 header as for 50.
 *
 * It never opens a transaction: call it inside the caller's (`Transactor.run`), and
 * map the views in the same one. It replaces the lazy entity graph the Kassenbuch mappers walked (book, employee,
 * lines, TSE row, corrected entry, one transfer-sibling query per header). It logs nothing: a broken transfer
 * pairing is reported where it always was, when the detail DTO is built.
 */
class KassenbuchEntryViewLoader(
    private val entries: KassenbuchRecordRepository,
    private val books: CashBookRecordRepository,
    private val zBons: ZBonCloseReader,
    private val tse: TseTransactionReader,
    private val employees: EmployeeRepository,
    private val paymentTypes: PaymentTypeRepository,
) {
    /** The view of the header with [headerId], or null when there is none. */
    fun load(headerId: Long): KassenbuchEntryView? = entries.findHeader(headerId)?.let { load(listOf(it)).single() }

    /** The view of each of [headers], in the order given. */
    fun load(headers: List<KassenbuchHeaderRecord>): List<KassenbuchEntryView> {
        if (headers.isEmpty()) return emptyList()

        val lines = entries.linesOf(headers.map { it.id }.distinct())
        val bookIds = headers.flatMap { listOfNotNull(it.cashBookId, it.counterpartyBookId) }.distinct()
        val booksById = books.findByIds(bookIds)
        val corrected = entries.findHeaders(headers.mapNotNull { it.correctsHeaderId }.distinct())
        val legs = entries.transferLegIds(headers.mapNotNull { it.transferId }.distinct())
        val zBonNumbers = zBons.numbersOf(headers.mapNotNull { it.zBonId }.distinct())
        val tseRows = tse.findByIds(headers.mapNotNull { it.tseTransactionId }.distinct())
        // The foreign key guarantees every employee exists; a miss is a 500, as a missing entity was.
        val employeeNumbers = employees.employeeNumbersByIds(headers.map { it.employeeId }.distinct())
        val paymentTypeNames = paymentTypeNamesFor(lines.values.flatten().mapNotNull { it.paymentTypeId })

        return headers.map { header ->
            val headerLines = lines[header.id].orEmpty()
            val lineTypeIds = headerLines.mapNotNull { it.paymentTypeId }.toSet()
            KassenbuchEntryView(
                header = header,
                lines = headerLines,
                cashBook = booksById.getValue(header.cashBookId),
                counterpartyBook = header.counterpartyBookId?.let { booksById[it] },
                correctedHeader = header.correctsHeaderId?.let { corrected[it] },
                transferSiblingIds = siblingsOf(header, legs),
                employeeNumber = employeeNumbers.getValue(header.employeeId),
                paymentTypeNames = paymentTypeNames.filterKeys { it in lineTypeIds },
                tse = header.tseTransactionId?.let { tseRows[it] },
                zBonNummer = header.zBonId?.let { zBonNumbers[it] },
            )
        }
    }

    /** The other headers sharing [header]'s transfer id, id-ordered (as [legs] holds them); empty without a transfer. */
    private fun siblingsOf(
        header: KassenbuchHeaderRecord,
        legs: Map<String, List<Long>>,
    ): List<Long> {
        val transfer = header.transferId ?: return emptyList()
        return legs[transfer].orEmpty().filter { it != header.id }
    }

    /** Name by id of every payment type, read once and only when [ids] is not empty. */
    private fun paymentTypeNamesFor(ids: List<Long>): Map<Long, String> {
        if (ids.isEmpty()) return emptyMap()
        return paymentTypes.getAllPaymentTypes(includeInactive = true).associate { it.id to it.name }
    }
}
