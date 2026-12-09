package org.example.project.features.supplier.data.service

import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.repository.InvoiceRecordRepository

/**
 * Resolves an invoice's asserted seller to a creditor and links it, on records only.
 *
 * [SupplierResolver] decides the creditor and never writes the invoice; this class builds its
 * [InvoiceSellerFacts] from the [InvoiceRecord] and, when the invoice was unlinked and a creditor came back,
 * writes the link with [InvoiceRecordRepository.linkSupplierIfUnlinked]. A link that already exists is never
 * replaced (the resolver returns it as-is, and the write is conditional on `supplier_id IS NULL`).
 *
 * **Called in its own transaction, after the invoice's has committed** (the parse path and hand capture
 * both do so, and swallow a failure). Resolution may insert a party, a creditor role and a bank account, and
 * a database error there — two uploads minting one creditor at once, say — aborts the transaction it runs
 * in on PostgreSQL. Inside the invoice's transaction that would cost the invoice itself; in a transaction of
 * its own it costs only the link, which the next supplier backfill or an operator can make later.
 *
 * Opens no transaction itself: it runs inside the caller's.
 */
class InvoiceSupplierAssignment(
    private val resolver: SupplierResolver,
    private val invoices: InvoiceRecordRepository,
) {
    fun assign(invoice: InvoiceRecord): SupplierResolution {
        val facts = factsOf(invoice)
        val resolution = resolver.resolve(facts)
        val supplier = resolution.supplier ?: return resolution
        if (facts.linkedSupplierId == null) {
            invoices.linkSupplierIfUnlinked(invoice.id, supplier.id)
        }
        return resolution
    }

    private fun factsOf(invoice: InvoiceRecord): InvoiceSellerFacts {
        val header = invoice.header
        return InvoiceSellerFacts(
            invoiceId = invoice.id,
            linkedSupplierId = invoice.supplierId,
            sellerName = header.sellerName,
            sellerVatId = header.sellerVatId,
            sellerTaxNumber = header.sellerTaxNumber,
            sellerStreet = header.sellerStreet,
            sellerZip = header.sellerZip,
            sellerCity = header.sellerCity,
            sellerCountry = header.sellerCountry,
            sellerEmail = header.sellerEmail,
            sellerPhone = header.sellerPhone,
            paymentIban = header.paymentIban,
        )
    }
}
