package org.example.project.features.matching.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.db.DatabaseEngine
import org.example.project.features.matching.domain.models.OpenInvoiceRow
import org.example.project.features.matching.domain.models.OpenSalesInvoiceRow
import org.example.project.features.matching.domain.models.SettleableInstalmentRow
import org.example.project.features.matching.domain.repository.MatchCandidateRepository
import org.example.project.money.Decimal
import java.math.BigDecimal

/**
 * [MatchCandidateRepository] on any [DatabaseEngine] (SQLite or PostgreSQL), over `MatchCandidates.sq`. Never
 * opens a transaction. Money crosses into the records as [BigDecimal] at scale 4 (the adapters decode at it).
 * `IN` lists are chunked at [IN_LIST_CHUNK] ids.
 */
class MatchCandidateRepositoryImpl(
    engine: DatabaseEngine,
) : MatchCandidateRepository {
    private val queries = AccountingDatabases.create(engine.driver).matchCandidatesQueries

    override fun openInvoices(
        bookedFrom: LocalDateTime?,
        limit: Int,
    ): List<OpenInvoiceRow> =
        queries
            .selectOpenInvoices(bookedFrom, limit.toLong()) { id, number, reference, supplierId, issueDate, dueDate, open, due, gross ->
                OpenInvoiceRow(
                    id = id,
                    invoiceNumber = number,
                    paymentReference = reference,
                    supplierId = supplierId,
                    issueDate = issueDate,
                    dueDate = dueDate,
                    openAmount = open?.let(::toDecimal),
                    amountDue = due?.let(::toDecimal),
                    taxInclusiveTotal = gross?.let(::toDecimal),
                )
            }.executeAsList()

    override fun openSalesInvoices(
        bookedFrom: LocalDateTime?,
        limit: Int,
    ): List<OpenSalesInvoiceRow> =
        queries
            .selectOpenSalesInvoices(bookedFrom, limit.toLong()) { id, number, reference, debtorId, issueDate, dueDate, open, due, gross ->
                OpenSalesInvoiceRow(
                    id = id,
                    invoiceNumber = number,
                    paymentReference = reference,
                    debtorId = debtorId,
                    issueDate = issueDate,
                    dueDate = dueDate,
                    openAmount = open?.let(::toDecimal),
                    amountDue = due?.let(::toDecimal),
                    taxInclusiveTotal = gross?.let(::toDecimal),
                )
            }.executeAsList()

    override fun settleableInstalments(limit: Int): List<SettleableInstalmentRow> =
        queries
            .selectSettleableInstalments(limit.toLong()) {
                instalmentId,
                contractId,
                name,
                supplierId,
                mandateId,
                expected,
                contractExpected,
                tolerancePct,
                toleranceAbs,
                dueDate,
                open,
                ->
                SettleableInstalmentRow(
                    instalmentId = instalmentId,
                    contractId = contractId,
                    contractName = name,
                    supplierId = supplierId,
                    sepaMandateId = mandateId,
                    expectedAmount = expected?.let(::toDecimal),
                    contractExpectedAmount = contractExpected?.let(::toDecimal),
                    tolerancePct = tolerancePct?.let(::toDecimal),
                    toleranceAbs = toleranceAbs?.let(::toDecimal),
                    dueDate = dueDate,
                    openAmount = open?.let(::toDecimal),
                )
            }.executeAsList()

    override fun supplierIdForIban(iban: String?): Long? {
        val key = iban?.takeIf { it.isNotBlank() } ?: return null
        return queries.selectSupplierIdForIban(key).executeAsOneOrNull()
    }

    override fun supplierIdForCreditorId(creditorId: String?): Long? {
        val key = creditorId?.takeIf { it.isNotBlank() } ?: return null
        return queries.selectSupplierIdForCreditorId(key).executeAsOneOrNull()
    }

    override fun supplierNormalizedNames(supplierIds: Collection<Long>): Map<Long, String> =
        chunked(supplierIds)
            .flatMap { chunk -> queries.selectSupplierNormalizedNames(chunk) { id, name -> id to name }.executeAsList() }
            .toMap()

    override fun debtorNames(debtorIds: Collection<Long>): Map<Long, String> =
        chunked(debtorIds)
            .flatMap { chunk -> queries.selectDebtorNames(chunk) { id, name -> id to name }.executeAsList() }
            .toMap()

    private fun chunked(ids: Collection<Long>): List<List<Long>> = ids.distinct().chunked(IN_LIST_CHUNK)

    /** The one read conversion: the stored [Decimal] (at scale 4) to [BigDecimal], keeping the scale. */
    private fun toDecimal(value: Decimal): BigDecimal = BigDecimal(value.toPlainString())

    private companion object {
        const val IN_LIST_CHUNK = 500
    }
}
