package org.example.project.features.kassenbuch.data.service

import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryView

/**
 * One Kassenbuch entry as the DATEV Kassenbuch exports read it, assembled by [KassenbuchExportSource] inside the
 * export's read transaction and used after it, so the PDF and ZIP work runs with no transaction open.
 *
 * - [linkedDocument] is the `documents` row the entry links, null when it links none (active or not: each exporter
 *   decides what an inactive one means, as it always did).
 * - [supplierInvoiceNumber] is the supplier's invoice number of a linked `INVOICE` document: the normalized
 *   invoice's number, else the frozen legacy row's. Null when the entry links no invoice document or neither row
 *   carries a number; the XML ledger then falls back to the Belegfeld ([DatevBelegfeld1]).
 */
data class KassenbuchExportEntry(
    val view: KassenbuchEntryView,
    val linkedDocument: DocumentRecord?,
    val supplierInvoiceNumber: String?,
)
