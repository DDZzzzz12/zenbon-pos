package org.example.project.features.document.data.repository

/**
 * How a cancelled incoming invoice and its correction (Storno, T9-19) find each other — defined once.
 *
 * An incoming invoice is never deleted; the operator cancels it by a **correction**: a second
 * `invoice` row carrying the original's totals negated, written by `InvoiceCancellationServiceImpl`.
 * The schema has no "cancelled" column and none may be added for this, so the pair is expressed in
 * columns that already exist:
 *
 * - the correction's `invoice.extraction_source` is [EXTRACTION_SOURCE] — the
 *   one value only this system writes. The type code alone would not do: a supplier's own `381`
 *   Gutschrift or `384` Korrektur parsed from XML is a real document, not our Storno;
 * - it references the **same Beleg** (`source_document_id`) — the paper that proves the original is
 *   also the evidence for its reversal, so a Storno is only possible on an invoice that has one;
 * - its BT-25 (`preceding_invoice_reference`) is the original's invoice number, null-safe equal, and
 *   its id is higher than the original's.
 *
 * `source_document_id` is non-unique — one scan may carry several invoices — so the number is what
 * tells them apart. Both halves are frozen once paired (the service refuses content and booking
 * writes), so neither the number nor the document can drift and break the link afterwards.
 *
 * **The rule itself lives in [InvoiceStornoRule]** (pure, on `InvoiceStornoKey`s); code reaches it through
 * `InvoiceStornoResolver`. This object holds only the two constants a correction is written with.
 */
object InvoiceStorno {
    /** The `extraction_source` of a correction. Fits the column's 20 characters. */
    const val EXTRACTION_SOURCE = "STORNO"

    /** BT-3 of a correction: `381`, as the outgoing side's Gutschrift uses for its Storno. */
    const val TYPE_CODE = "381"
}
