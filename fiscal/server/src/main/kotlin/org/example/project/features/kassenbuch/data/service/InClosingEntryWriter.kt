package org.example.project.features.kassenbuch.data.service

import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.kassenbuch.domain.KassenbuchEntryDrafts
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.mapper.toKassenbuchEntryData
import org.example.project.features.kassenbuch.mapper.toLineItemData
import java.util.UUID

/**
 * Writes one fiscal Kassenbuch entry INSIDE the Z-Bon's transaction (F58) — the in-closing tip
 * payouts and the drawer count's Kassendifferenz — PENDING, with its Eigenbeleg linked, returning the
 * payload the closing signs in phase 2 after the commit.
 *
 * The same steps as phase 1 of `KassenbuchServiceImpl.createSignedEntry` (request validation, the
 * same request→entry mappers, PENDING, the mandatory document link, [KassenbuchSigningPayload]) minus
 * what the closing already owns: the advisory lock, the terminal guard and the signing itself.
 *
 * Rows only, on records, inside the closing's write transaction: the header and its lines through
 * [KassenbuchEntryWriter], the link through [KassenbuchDocumentLinks]. Each touches only the new entry (the closing's
 * sweep loads it afterwards).
 */
internal object InClosingEntryWriter {
    data class Written(
        val header: KassenbuchHeaderRecord,
        val belegNr: String,
        val payload: KassenbuchSigningPayload.Payload,
    )

    /** Requires the closing's ambient transaction, with `FiscalLocks.CASH_LEDGER` held. */
    fun write(
        writer: KassenbuchEntryWriter,
        links: KassenbuchDocumentLinks,
        books: CashBookRecordRepository,
        shopId: Long,
        operatorId: UUID,
        request: KassenbuchDto.CreateKassenbuchEntryRequestDto,
        belegNr: String,
        systemLineKinds: Set<KassenbuchLineKind> = emptySet(),
    ): Written {
        val errors = request.validate(systemLineKinds)
        check(errors.isEmpty()) { "In-closing Kassenbuch request is invalid: ${errors.first()}" }
        val documentId = checkNotNull(request.documentId) { "In-closing Kassenbuch entry has no Eigenbeleg" }

        val headerData = request.toKassenbuchEntryData(request.lines.first(), belegNr)
        val lineItems = request.lines.map { request.toLineItemData(it) }
        val header = writer.create(KassenbuchEntryDrafts.of(shopId, operatorId, headerData, lineItems, TseSigningStatus.PENDING))
        val book = checkNotNull(books.findById(header.cashBookId)) { "Cash book ${header.cashBookId} of in-closing entry ${header.id} not found" }
        check(book.isFiscal) { "In-closing Kassenbuch entry landed in non-fiscal cash book ${header.cashBookId}" }
        links.link(header.id, documentId)
        return Written(header, belegNr, KassenbuchSigningPayload.of(headerData, correctedEntryType = null, lineItems = lineItems))
    }
}
