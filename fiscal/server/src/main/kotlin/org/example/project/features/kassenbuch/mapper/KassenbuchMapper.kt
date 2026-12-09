/**
 * Mapper functions for Kassenbuch entity and DTO conversions.
 *
 * Provides bidirectional conversion between DATEV-compliant kassenbuch entities
 * and DTOs with proper field mapping and data transformation for API responses.
 * Handles German accounting field formats and business rule validations.
 *
 * Supports header/line-item structure for multi-VAT receipts.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.kassenbuch.mapper

import kotlinx.datetime.number
import org.example.project.core.domain.dto.document.DocumentSummaryDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.utils.datev.VatRateNormalizer
import org.example.project.features.kassenbuch.domain.KassenbuchDatevText
import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryView
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchLineItemRecord
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.formatVorzBetragForDatev
import org.example.project.utils.formatter.toDecimalString
import org.slf4j.LoggerFactory
import java.math.BigDecimal

/**
 * File-level logger for the mapper's one non-obvious lookup, the transfer counter-leg resolution.
 * The mapper is a set of top-level functions, so there is no class to name it after.
 */
private val mapperLogger = LoggerFactory.getLogger("KassenbuchMapper")

/**
 * Converts a [KassenbuchEntryView] to a grouped summary DTO, for list/card displays where grouped multi-VAT entries
 * are shown. Reads only the view, so it needs no transaction.
 *
 * @param currency Shop's configured ISO 4217 code, resolved once per request by the calling
 *   service. Required rather than defaulted so a mapper can never silently fall back to "EUR".
 */
fun KassenbuchEntryView.toGroupedSummaryDto(currency: String): KassenbuchDto.KassenbuchGroupedSummaryDto =
    groupedSummaryDto(header, lines, employeeNumber, paymentTypeNames, currency)

/**
 * The grouped summary DTO of one entry, from its records: the body behind `toGroupedSummaryDto`.
 * [paymentTypeNames] names the payment type of each line that carries one, by id.
 */
private fun groupedSummaryDto(
    header: KassenbuchHeaderRecord,
    lines: List<KassenbuchLineItemRecord>,
    employeeNumber: String,
    paymentTypeNames: Map<Long, String>,
    currency: String,
): KassenbuchDto.KassenbuchGroupedSummaryDto {
    // Convert line items to DTOs
    val lineItemDtos =
        lines.map { lineItem ->
            KassenbuchDto.KassenbuchEntryLineItemDto(
                id = lineItem.id,
                vorzBetrag = lineItem.vorzBetrag.toDecimalString(),
                ustSatz = lineItem.ustSatz,
                belegtext = KassenbuchDatevText.effectiveBelegtext(header, lineItem),
                kind = lineItem.kind,
                paymentTypeName = lineItem.paymentTypeId?.let { paymentTypeNames[it] },
            )
        }

    return KassenbuchDto.KassenbuchGroupedSummaryDto(
        headerId = header.id,
        cashBookId = header.cashBookId,
        belegNr = header.belegNr,
        entryType = header.entryType,
        belegtext = header.belegtext,
        belegDatum = header.belegDatum,
        waehrung = header.waehrung,
        // toPlainString(), never toString(): BigDecimal.toString() emits scientific notation
        // for small values ("1E-7"), which Decimal.parse rejects by design.
        totalAmount = header.totalAmount.toPlainString(),
        lineItems = lineItemDtos,
        currentBalance = header.currentBalance.toPlainString(),
        employeeNumber = employeeNumber,
        isLocked = header.isLocked,
        createdAt = header.createdAt.toString(),
        hasLinkedDocuments = header.hasLinkedDocument(),
        linkedDocumentCount = header.linkedDocumentCount(),
        currency = currency,
    )
}

/**
 * Converts a [KassenbuchEntryView] to a KassenbuchEntryResponseDto, for detailed views and export operations where
 * all fields are needed. Includes the TSE data. Uses the first line for the amount/VAT fields. Reads only the view.
 */
fun KassenbuchEntryView.toKassenbuchEntryResponseDto(): KassenbuchDto.KassenbuchEntryResponseDto {
    // Use first line item for legacy single-entry response
    val firstLineItem = lines.firstOrNull()

    return KassenbuchDto.KassenbuchEntryResponseDto(
        id = header.id,
        shopId = header.shopId,
        entryType = header.entryType,
        currentBalance = header.currentBalance.toDecimalString(),
        // DATEV Fields
        waehrung = header.waehrung,
        vorzBetrag = firstLineItem?.vorzBetrag?.toDecimalString() ?: header.totalAmount.toDecimalString(),
        belegNr = header.belegNr,
        belegDatum = header.belegDatum,
        belegtext = header.belegtext,
        // Legacy single-entry projection: the FIRST line's rate stands in for the whole entry, which
        // is only ever right for a single-line entry. On a Z-Bon closing whose only line is the
        // non-taxable Trinkgeld line (a day with a tip and no taxable turnover) this reads "0" —
        // the placeholder rate that line carries so the DATEV Buchungsstapel export can resolve an
        // account for it at all (see the tip line in ZBonServiceImpl, task P1.3a). It is imprecise
        // for exactly the reason it exists: a non-taxable tip is not zero-RATED turnover. Display
        // only — every fiscal consumer reads the line items, not this field.
        uStSatz = firstLineItem?.ustSatz,
        bu = header.bu,
        gegenkonto = header.gegenkonto,
        kost1 = header.kost1,
        kost2 = header.kost2,
        kostmenge = firstLineItem?.kostmenge?.toString(),
        skonto = firstLineItem?.skonto?.toString(),
        nachricht = header.nachricht,
        isLocked = header.isLocked,
        // System Fields
        employeeNumber = employeeNumber,
        createdAt = header.createdAt.toString(),
        // TSE Integration Fields (KassenSichV compliance)
        tseTransactionId = tse?.id,
        tseSignature = tse?.signature,
        tseTransactionNumber = tse?.transactionNumber,
        tseSignedAt = tse?.endTime?.toString(),
        // DATEV Export Fields
        datevAmountString = formatVorzBetragForDatev(firstLineItem?.vorzBetrag ?: header.totalAmount),
        datevDateString = KassenbuchDatevText.datevDateString(header),
        formattedBookingText = KassenbuchDatevText.formattedBookingText(header),
        canBeExported = KassenbuchDatevText.canBeExported(this),
        datevExportLine = KassenbuchDatevText.datevExportLines(this).firstOrNull() ?: "",
        lateBookingReason = header.lateBookingReason,
    )
}

/**
 * Converts a [KassenbuchEntryView] to a full grouped detail DTO, for dialog displays where complete DATEV and TSE
 * fields are needed. Reads only the view; the transfer counter-leg is chosen from the view's
 * [KassenbuchEntryView.transferSiblingIds] by [counterpartyHeaderIdOrNull], which warns on a broken pairing.
 *
 * @param currency Shop's configured ISO 4217 code, resolved once per request by the calling
 *   service. Required rather than defaulted so a mapper can never silently fall back to "EUR".
 * @param linkedDocument The linked document's summary (`KassenbuchDocuments.linkedDocumentOf`), or null.
 *   Required for the same reason: a default would silently drop the attachment from the detail.
 */
fun KassenbuchEntryView.toGroupedDetailDto(
    currency: String,
    linkedDocument: DocumentSummaryDto?,
    alreadyReversed: Boolean = false,
): KassenbuchDto.KassenbuchGroupedDetailDto {
    // Convert line items to detail DTOs
    val lineItemDtos =
        lines.map { lineItem ->
            lineItem.toLineItemDetailDto(header, lineItem.paymentTypeId?.let { paymentTypeNames[it] })
        }

    return KassenbuchDto.KassenbuchGroupedDetailDto(
        headerId = header.id,
        belegNr = header.belegNr,
        entryType = header.entryType,
        belegtext = header.belegtext,
        belegDatum = header.belegDatum,
        waehrung = header.waehrung,
        // toPlainString(), never toString() — see groupedSummaryDto.
        totalAmount = header.totalAmount.toPlainString(),
        currentBalance = header.currentBalance.toPlainString(),
        employeeNumber = employeeNumber,
        isLocked = header.isLocked,
        createdAt = header.createdAt.toString(),
        // Full DATEV fields
        bu = header.bu,
        gegenkonto = header.gegenkonto,
        kost1 = header.kost1,
        kost2 = header.kost2,
        nachricht = header.nachricht,
        // TSE fields
        tseTransactionId = tse?.id,
        tseSignature = tse?.signature,
        tseTransactionNumber = tse?.transactionNumber,
        tseSignedAt = tse?.endTime?.toString(),
        // Line items
        lineItems = lineItemDtos,
        // Linked documents
        hasLinkedDocuments = header.hasLinkedDocument(),
        linkedDocumentCount = header.linkedDocumentCount(),
        linkedDocument = linkedDocument,
        correctsHeaderId = correctedHeader?.id,
        correctsBelegNr = correctedHeader?.belegNr,
        correctionRole = header.correctionRole,
        alreadyReversed = alreadyReversed,
        isZbonAggregate = header.isZbonAggregate,
        lateBookingReason = header.lateBookingReason,
        currency = currency,
        // Transfer link — see counterpartyHeaderIdOrNull for what null means here.
        transferId = header.transferId,
        counterpartyHeaderId = counterpartyHeaderIdOrNull(),
        counterpartyBookName = counterpartyBook?.name,
    )
}

/**
 * The id of the other leg of this entry's transfer, or `null` when there is no unambiguous one: the record twin of
 * the former entity `counterpartyHeaderIdOrNull`, with the same rule and the same WARN on [mapperLogger].
 *
 * A transfer is written as exactly two headers sharing one `transfer_id`
 * (`CashBookTransferServiceImpl.createTransfer`), so the sibling set is expected to hold exactly one
 * row. Both degenerate cases collapse to `null` on purpose rather than picking a row:
 * - **none** — the partner leg is missing, which is a data anomaly, not a link the UI may invent;
 * - **more than one** — the id no longer identifies a single movement of money, and guessing which
 *   leg to open would present one arbitrary half of it as *the* counter-booking.
 *
 * Both are logged at WARN because either means the transfer pairing is broken, and neither should
 * ever be reached in a healthy ledger. It runs only when the detail DTO is built, as it always did, so a list read
 * of the same entry logs nothing.
 */
private fun KassenbuchEntryView.counterpartyHeaderIdOrNull(): Long? {
    val transfer = header.transferId ?: return null
    val selfId = header.id
    val siblingIds = transferSiblingIds

    if (siblingIds.size != 1) {
        mapperLogger.warn(
            "Transfer {} on header {} has {} counter-leg(s) ({}); reporting no counter-booking",
            transfer,
            selfId,
            siblingIds.size,
            siblingIds,
        )
        return null
    }
    return siblingIds.single()
}

/**
 * Converts a line record of [header] to a detail DTO: every per-line field and the line's DATEV export line.
 * [paymentTypeName] is the name of the line's payment type, null when it has none.
 */
fun KassenbuchLineItemRecord.toLineItemDetailDto(
    header: KassenbuchHeaderRecord,
    paymentTypeName: String?,
): KassenbuchDto.KassenbuchLineItemDetailDto =
    KassenbuchDto.KassenbuchLineItemDetailDto(
        id = id,
        lineNumber = lineNumber,
        vorzBetrag = vorzBetrag.toDecimalString(),
        ustSatz = ustSatz,
        belegtext = belegtext,
        kostmenge = kostmenge?.toString(),
        skonto = skonto?.toString(),
        subBalance = subBalance.toDecimalString(),
        kind = kind,
        paymentTypeName = paymentTypeName,
        datevExportLine = KassenbuchDatevText.datevExportLine(header, this),
    )

/** Whether the entry has a linked document (the rule the entity mapper used). */
private fun KassenbuchHeaderRecord.hasLinkedDocument(): Boolean = linkedDocumentId != null

/** 1 when the entry has a linked document, else 0 (the rule the entity mapper used). */
private fun KassenbuchHeaderRecord.linkedDocumentCount(): Int = if (linkedDocumentId != null) 1 else 0

/**
 * Converts a CreateKassenbuchEntryRequestDto with a specific EntryLineDto to KassenbuchData.
 *
 * This function is used for creating header data with shared DATEV fields.
 *
 * @receiver CreateKassenbuchEntryRequestDto to convert
 * @param firstLine The first entry line (for total amount calculation)
 * @param belegNr The shared document number for all entries in the group
 * @return KassenbuchData for header creation
 */

/**
 * Parses a signed document-amount string and flips it to cash-flow sign (spec §1.3), exactly in
 * [BigDecimal] — no floating-point op touches the value that later reaches TSE signing. Returns the
 * signed amount as a plain decimal string, the wire/carrier representation.
 */
private fun KassenbuchDto.CreateKassenbuchEntryRequestDto.signedAmount(amount: String): String {
    val parsed = amount.toBigDecimalOrNull() ?: BigDecimal.ZERO
    return (if (entryType.isIncoming) parsed else parsed.negate()).toPlainString()
}

@Suppress("DefaultLocale")
fun KassenbuchDto.CreateKassenbuchEntryRequestDto.toKassenbuchEntryData(
    firstLine: KassenbuchDto.EntryLineDto,
    belegNr: String,
): KassenbuchDto.KassenbuchData {
    val effectiveBelegDatum =
        belegDatum ?: run {
            val now = currentTimeStamp()
            String.format("%02d.%02d.%04d", now.day, now.month.number, now.year)
        }

    return KassenbuchDto.KassenbuchData(
        entryType = entryType,
        waehrung = waehrung,
        belegNr = belegNr,
        // Document sign -> cash-flow sign (spec §1.3), computed exactly in Decimal.
        vorzBetrag = signedAmount(firstLine.amount),
        belegDatum = effectiveBelegDatum,
        belegtext = belegtext,
        uStSatz = firstLine.vatRate?.let { VatRateNormalizer.normalize(it) },
        bu = bu,
        gegenkonto = gegenkonto,
        kost1 = kost1,
        kost2 = kost2,
        kostmenge = kostmenge?.toDoubleOrNull(),
        skonto = skonto?.toDoubleOrNull(),
        nachricht = nachricht,
        cashBookId = cashBookId,
    )
}

/**
 * Converts an EntryLineDto to LineItemData.
 *
 * This function creates line item data containing only line-specific fields
 * (amount, VAT rate, kind). Used for multi-line entries where each line
 * represents a different VAT rate / line kind within the same receipt.
 *
 * @receiver CreateKassenbuchEntryRequestDto for entry type information
 * @param line The entry line to convert
 * @return LineItemData for repository line item creation
 */
fun KassenbuchDto.CreateKassenbuchEntryRequestDto.toLineItemData(line: KassenbuchDto.EntryLineDto): KassenbuchDto.LineItemData =
    KassenbuchDto.LineItemData(
        vorzBetrag = signedAmount(line.amount),
        // store the canonical rate so mapping lookups need no historical variants
        ustSatz = line.vatRate?.let { VatRateNormalizer.normalize(it) },
        belegtext = line.belegtext,
        // header-level Kostmenge/Skonto fan out only to STANDARD (goods) lines (spec §2)
        kostmenge = if (line.kind == KassenbuchLineKind.STANDARD) kostmenge?.toDoubleOrNull() else null,
        skonto = if (line.kind == KassenbuchLineKind.STANDARD) skonto?.toDoubleOrNull() else null,
        kind = line.kind,
    )
