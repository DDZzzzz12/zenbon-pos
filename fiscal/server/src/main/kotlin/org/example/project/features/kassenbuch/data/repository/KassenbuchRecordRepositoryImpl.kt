package org.example.project.features.kassenbuch.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.CorrectionRole
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryFilter
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchLineItemRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchLinkSummaryRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchSigningBook
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchEntry
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.fiscal.db.FiscalDatabases
import org.example.project.money.Decimal
import org.example.project.utils.toBigDecimal
import org.example.project.utils.toDecimal
import java.math.BigDecimal
import java.util.UUID

/**
 * [KassenbuchRecordRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a
 * transaction: every call runs in the caller's.
 *
 * Id lists are read in chunks of [IN_LIST_CHUNK]; a chunked read with an order (and a limit) is merged in Kotlin in
 * the same order before the limit applies. A new entry's id is read back with `EngineSql.lastInsertId()` in the same
 * transaction, right after its header insert.
 */
class KassenbuchRecordRepositoryImpl(
    private val engine: DatabaseEngine,
) : KassenbuchRecordRepository {
    private val queries = FiscalDatabases.create(engine.driver).kassenbuchQueries

    override fun findHeader(id: Long): KassenbuchHeaderRecord? = queries.selectHeaderById(id, ::header).executeAsOneOrNull()

    override fun findHeaders(ids: Collection<Long>): Map<Long, KassenbuchHeaderRecord> =
        ids
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectHeadersByIds(chunk, ::header).executeAsList() }
            .associateBy { it.id }

    override fun linesOf(headerIds: Collection<Long>): Map<Long, List<KassenbuchLineItemRecord>> =
        headerIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectLinesOfHeaders(chunk, ::line).executeAsList() }
            .sortedBy { it.id }
            .groupBy { it.headerId }

    override fun entriesCreatedBetween(filter: KassenbuchEntryFilter): List<KassenbuchHeaderRecord> {
        val allDocuments = !filter.unlinkedOnly
        val books = filter.cashBookIds
        if (books == null) {
            return queries
                .selectCreatedBetweenAllBooks(filter.shopId, filter.fromInclusive, filter.toExclusive, allDocuments, ::header)
                .executeAsList()
        }
        return books
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk ->
                queries
                    .selectCreatedBetweenInBooks(filter.shopId, chunk, filter.fromInclusive, filter.toExclusive, allDocuments, ::header)
                    .executeAsList()
            }.sortedWith(NEWEST_CREATED_FIRST)
    }

    override fun search(
        shopId: Long,
        term: String,
        cashBookIds: List<Long>?,
        limit: Int,
    ): List<KassenbuchHeaderRecord> {
        // Both sides lowered: the column by SQL LOWER, the term here, so an upper-case term still matches.
        val pattern = "%${term.lowercase()}%"
        if (cashBookIds == null) {
            return queries.searchAllBooks(shopId, pattern, limit.toLong(), ::header).executeAsList()
        }
        return cashBookIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.searchInBooks(shopId, chunk, pattern, limit.toLong(), ::header).executeAsList() }
            .sortedWith(NEWEST_CREATED_FIRST)
            .take(limit)
    }

    override fun recent(
        shopId: Long,
        cashBookId: Long?,
        limit: Int,
    ): List<KassenbuchHeaderRecord> =
        if (cashBookId == null) {
            queries.selectRecentAllBooks(shopId, limit.toLong(), ::header).executeAsList()
        } else {
            queries.selectRecentInBook(shopId, cashBookId, limit.toLong(), ::header).executeAsList()
        }

    override fun currentBalance(
        shopId: Long,
        cashBookId: Long,
    ): BigDecimal = queries.selectCurrentBalance(shopId, cashBookId).executeAsOneOrNull()?.toBigDecimal() ?: BigDecimal.ZERO

    override fun balanceBefore(
        at: LocalDateTime,
        cashBookId: Long,
    ): BigDecimal = queries.selectBalanceBefore(cashBookId, at).executeAsOneOrNull()?.toBigDecimal() ?: BigDecimal.ZERO

    override fun entriesInWindow(
        start: LocalDateTime,
        end: LocalDateTime,
        cashBookId: Long,
    ): List<KassenbuchHeaderRecord> = queries.selectInWindow(cashBookId, start, end, ::header).executeAsList()

    override fun countUndocumentedInWindow(
        start: LocalDateTime,
        end: LocalDateTime,
    ): Int = queries.countUndocumentedInWindow(start, end).executeAsOne().toInt()

    override fun hasReversal(headerId: Long): Boolean = queries.selectReversalOf(headerId).executeAsOneOrNull() != null

    override fun correctionsOf(headerId: Long): List<KassenbuchHeaderRecord> = queries.selectCorrectionsOf(headerId, ::header).executeAsList()

    override fun transferLegIds(transferIds: Collection<String>): Map<String, List<Long>> =
        transferIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectTransferLegs(chunk) { transferId, id -> checkNotNull(transferId) to id }.executeAsList() }
            .sortedBy { (_, id) -> id }
            .groupBy({ (transferId, _) -> transferId }, { (_, id) -> id })

    override fun hasEntriesInBook(cashBookId: Long): Boolean = queries.selectAnyInBook(cashBookId).executeAsOneOrNull() != null

    override fun hasUnlockedEntriesInBook(cashBookId: Long): Boolean = queries.selectAnyUnlockedInBook(cashBookId).executeAsOneOrNull() != null

    override fun hasUnlockedEntries(): Boolean = queries.selectAnyUnlocked().executeAsOneOrNull() != null

    override fun hasUnlockedFiscalEntries(): Boolean = queries.selectAnyUnlockedInFiscalBook().executeAsOneOrNull() != null

    override fun firstUnlockedBookId(): Long? = queries.selectFirstUnlockedBookId().executeAsOneOrNull()

    override fun earliestCreatedAtInBook(cashBookId: Long): LocalDateTime? = queries.selectEarliestCreatedAtInBook(cashBookId).executeAsOneOrNull()

    override fun earliestUnlockedCreatedAt(): LocalDateTime? = queries.selectEarliestUnlockedCreatedAt().executeAsOneOrNull()

    override fun lastLockedInBooks(bookIds: Collection<Long>): KassenbuchHeaderRecord? =
        bookIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .mapNotNull { chunk -> queries.selectLastLockedInBooks(chunk, ::header).executeAsOneOrNull() }
            .maxByOrNull { it.id }

    override fun linkSummaries(documentIds: Collection<Long>): Map<Long, KassenbuchLinkSummaryRecord> =
        documentIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk ->
                queries
                    .selectLinkSummaries(chunk) { id, linkedDocumentId, belegNr, belegtext, belegDatum, totalAmount ->
                        KassenbuchLinkSummaryRecord(
                            headerId = id,
                            linkedDocumentId = checkNotNull(linkedDocumentId),
                            belegNr = belegNr,
                            belegtext = belegtext,
                            belegDatum = belegDatum,
                            totalAmount = totalAmount.toBigDecimal(),
                        )
                    }.executeAsList()
            }.associateBy { it.linkedDocumentId }

    override fun linkedAmong(documentIds: Collection<Long>): Set<Long> =
        documentIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectLinkedAmong(chunk).executeAsList().mapNotNull { it.linked_document_id } }
            .toSet()

    override fun bookOf(headerId: Long): KassenbuchSigningBook? =
        queries
            .selectBookOfHeader(headerId) { isFiscal, name -> KassenbuchSigningBook(isFiscal = isFiscal, name = name) }
            .executeAsOneOrNull()

    override fun recordSigning(
        headerId: Long,
        tseTransactionId: Long?,
        status: TseSigningStatus,
    ): Boolean {
        val rows =
            if (tseTransactionId == null) {
                queries.recordSigningStatus(status = status.name, headerId = headerId)
            } else {
                queries.recordSigningLinked(tseTransactionId = tseTransactionId, status = status.name, headerId = headerId)
            }
        return rows.value == 1L
    }

    override fun setLinkedDocument(
        headerId: Long,
        documentId: Long,
    ): Boolean = queries.setLinkedDocument(documentId = documentId, headerId = headerId).value == 1L

    override fun belegNrsInSeries(
        cashBookId: Long,
        prefix: String,
    ): List<String> = queries.selectBelegNrsInSeries(cashBookId, "$prefix-%").executeAsList()

    override fun lastBalanceInBook(cashBookId: Long): BigDecimal =
        queries.selectLastBalanceInBook(cashBookId).executeAsOneOrNull()?.toBigDecimal() ?: BigDecimal.ZERO

    override fun insertEntry(
        entry: NewKassenbuchEntry,
        cashBookId: Long,
        openingBalance: BigDecimal,
        createdAt: LocalDateTime,
    ): Long {
        val totalAmount = entry.lines.fold(BigDecimal.ZERO) { sum, line -> sum + line.vorzBetrag }
        queries.insertHeader(
            shopId = entry.shopId,
            cashBookId = cashBookId,
            counterpartyBookId = entry.counterpartyBookId,
            transferId = entry.transferId,
            employeeId = entry.employeeId.toString(),
            entryType = entry.entryType.name,
            belegNr = entry.belegNr,
            belegDatum = entry.belegDatum,
            belegtext = entry.belegtext,
            waehrung = entry.waehrung,
            bu = entry.bu,
            kost1 = entry.kost1,
            kost2 = entry.kost2,
            nachricht = entry.nachricht,
            lateBookingReason = entry.lateBookingReason,
            totalAmount = totalAmount.toDecimal(),
            currentBalance = (openingBalance + totalAmount).toDecimal(),
            tseSigningStatus = entry.tseSigningStatus.name,
            correctsHeaderId = entry.correctsHeaderId,
            correctionRole = entry.correctionRole?.name,
            isZbonAggregate = entry.isZbonAggregate,
            createdAt = createdAt,
        )
        val headerId = engine.sql.lastInsertId()
        var runningBalance = openingBalance
        entry.lines.forEachIndexed { index, line ->
            runningBalance += line.vorzBetrag
            queries.insertLine(
                headerId = headerId,
                lineNumber = index.toLong(),
                vorzBetrag = line.vorzBetrag.toDecimal(),
                ustSatz = line.ustSatz,
                belegtext = line.belegtext,
                kostmenge = line.kostmenge?.toDecimal(),
                skonto = line.skonto?.toDecimal(),
                subBalance = runningBalance.toDecimal(),
                kind = line.kind.name,
                paymentTypeId = line.paymentTypeId,
            )
        }
        return headerId
    }

    override fun headerLinkedTo(documentId: Long): Long? = queries.selectHeaderLinkedTo(documentId).executeAsOneOrNull()

    override fun clearLinkedDocument(headerId: Long): Boolean = queries.clearLinkedDocument(headerId).value == 1L

    override fun lockUnlockedInBook(
        cashBookId: Long,
        createdBefore: LocalDateTime,
        alsoHeaderId: Long?,
    ): Int {
        val rows =
            if (alsoHeaderId == null) {
                queries.lockUnlockedInBookBefore(cashBookId, createdBefore)
            } else {
                queries.lockUnlockedInBookBeforeOrHeader(cashBookId, createdBefore, alsoHeaderId)
            }
        return rows.value.toInt()
    }

    override fun findByTransferId(transferId: String): List<KassenbuchHeaderRecord> = queries.selectByTransferId(transferId, ::header).executeAsList()

    override fun headerExists(id: Long): Boolean = queries.selectHeaderExists(id).executeAsOneOrNull() != null

    override fun idsOfZBon(zBonId: Long): List<Long> = queries.selectIdsOfZBon(zBonId).executeAsList()

    override fun idsOfZBons(zBonIds: Collection<Long>): List<Long> =
        zBonIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectIdsOfZBons(chunk).executeAsList() }
            .sorted()

    override fun unsweptInBooks(bookIds: Collection<Long>): List<KassenbuchHeaderRecord> =
        bookIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectUnsweptInBooks(chunk, ::header).executeAsList() }
            .sortedBy { it.id }

    override fun sweepIntoZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int =
        ids
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .sumOf { chunk -> queries.sweepIntoZBon(zBonId = zBonId, ids = chunk).value.toInt() }

    override fun countUnlockedInBooks(bookIds: Collection<Long>): Int =
        bookIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .sumOf { chunk -> queries.countUnlockedInBooks(chunk).executeAsOne().toInt() }

    override fun exportCandidates(
        zBonIds: Collection<Long>,
        windowStart: LocalDateTime,
        windowEnd: LocalDateTime,
    ): List<KassenbuchHeaderRecord> {
        // Base's one `zbon_id IN … OR created_at BETWEEN …` read, as the chunked zbon_id reads plus one window read,
        // merged once per id in id order.
        val attributed =
            zBonIds
                .distinct()
                .chunked(IN_LIST_CHUNK)
                .flatMap { chunk -> queries.selectOfZBons(chunk, ::header).executeAsList() }
        val inWindow = queries.selectCreatedWithin(windowStart = windowStart, windowEnd = windowEnd, mapper = ::header).executeAsList()
        return (attributed + inWindow).distinctBy { it.id }.sortedBy { it.id }
    }

    /** One row of the explicit header column list every header select in `Kassenbuch.sq` shares, in the record's order. */
    @Suppress("LongParameterList")
    private fun header(
        id: Long,
        shopId: Long,
        cashBookId: Long,
        counterpartyBookId: Long?,
        transferId: String?,
        employeeId: String,
        entryType: String,
        belegNr: String,
        belegDatum: String,
        belegtext: String,
        waehrung: String,
        bu: String?,
        gegenkonto: String?,
        kost1: String?,
        kost2: String?,
        nachricht: String?,
        lateBookingReason: String?,
        totalAmount: Decimal,
        currentBalance: Decimal,
        tseTransactionId: Long?,
        zBonId: Long?,
        tseSigningStatus: String,
        linkedDocumentId: Long?,
        correctsHeaderId: Long?,
        correctionRole: String?,
        isLocked: Boolean,
        isZbonAggregate: Boolean,
        createdAt: LocalDateTime,
    ) = KassenbuchHeaderRecord(
        id = id,
        shopId = shopId,
        cashBookId = cashBookId,
        counterpartyBookId = counterpartyBookId,
        transferId = transferId,
        employeeId = UUID.fromString(employeeId),
        entryType = KassenbuchEntryType.valueOf(entryType),
        belegNr = belegNr,
        belegDatum = belegDatum,
        belegtext = belegtext,
        waehrung = waehrung,
        bu = bu,
        gegenkonto = gegenkonto,
        kost1 = kost1,
        kost2 = kost2,
        nachricht = nachricht,
        lateBookingReason = lateBookingReason,
        totalAmount = totalAmount.toBigDecimal(),
        currentBalance = currentBalance.toBigDecimal(),
        tseTransactionId = tseTransactionId,
        zBonId = zBonId,
        tseSigningStatus = TseSigningStatus.valueOf(tseSigningStatus),
        linkedDocumentId = linkedDocumentId,
        correctsHeaderId = correctsHeaderId,
        correctionRole = correctionRole?.let { CorrectionRole.valueOf(it) },
        isLocked = isLocked,
        isZbonAggregate = isZbonAggregate,
        createdAt = createdAt,
    )

    /** One row of `selectLinesOfHeaders`, in the record's order. */
    @Suppress("LongParameterList")
    private fun line(
        id: Long,
        headerId: Long,
        lineNumber: Long,
        vorzBetrag: Decimal,
        ustSatz: String?,
        belegtext: String?,
        kostmenge: Decimal?,
        skonto: Decimal?,
        subBalance: Decimal,
        kind: String,
        paymentTypeId: Long?,
    ) = KassenbuchLineItemRecord(
        id = id,
        headerId = headerId,
        lineNumber = lineNumber.toInt(),
        vorzBetrag = vorzBetrag.toBigDecimal(),
        ustSatz = ustSatz,
        belegtext = belegtext,
        kostmenge = kostmenge?.toBigDecimal(),
        skonto = skonto?.toBigDecimal(),
        subBalance = subBalance.toBigDecimal(),
        kind = KassenbuchLineKind.valueOf(kind),
        paymentTypeId = paymentTypeId,
    )

    private companion object {
        /** Ids per `IN` list, below every engine's bind-parameter limit. */
        const val IN_LIST_CHUNK = 500

        /** The order of every date-range and search read: newest `created_at` first, then id descending. */
        val NEWEST_CREATED_FIRST: Comparator<KassenbuchHeaderRecord> =
            compareByDescending<KassenbuchHeaderRecord> { it.createdAt }.thenByDescending { it.id }
    }
}
