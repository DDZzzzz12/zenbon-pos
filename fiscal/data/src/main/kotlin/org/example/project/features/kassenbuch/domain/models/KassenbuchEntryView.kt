package org.example.project.features.kassenbuch.domain.models

import org.example.project.features.tse.domain.models.TseTransactionRecord

/**
 * A Kassenbuch entry with everything its DTO and DATEV mappers read, assembled by
 * [org.example.project.features.kassenbuch.domain.service.KassenbuchEntryViewLoader] in a fixed number of queries.
 *
 * - [lines] are the header's lines in line-id order.
 * - [cashBook] is the entry's own book; [counterpartyBook] the other book of a transfer, null otherwise.
 * - [correctedHeader] is the entry this one corrects (a Storno or re-entry), null for an ordinary entry.
 * - [transferSiblingIds] are the other headers sharing the entry's `transfer_id` (itself excluded), in id order;
 *   empty when the entry has no transfer id. A healthy transfer has exactly one. Choosing the counter-leg from them,
 *   and warning when there is not exactly one, is the detail mapper's job, as it always was: the view only carries
 *   the facts, so loading a list of entries logs nothing.
 * - [paymentTypeNames] names the payment type of each line that carries one, by payment type id.
 * - [tse] is the entry's TSE transaction, null when unsigned; [zBonNummer] is the number of its Z-Bon, null when none.
 *
 * No defaults, so a caller cannot silently leave a part out.
 */
data class KassenbuchEntryView(
    val header: KassenbuchHeaderRecord,
    val lines: List<KassenbuchLineItemRecord>,
    val cashBook: CashBookRecord,
    val counterpartyBook: CashBookRecord?,
    val correctedHeader: KassenbuchHeaderRecord?,
    val transferSiblingIds: List<Long>,
    val employeeNumber: String,
    val paymentTypeNames: Map<Long, String>,
    val tse: TseTransactionRecord?,
    val zBonNummer: Long?,
)
