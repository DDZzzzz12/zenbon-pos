package org.example.project.features.supplier.data.service

import org.example.project.features.partner.domain.models.BusinessPartnerRecord
import org.example.project.features.partner.domain.models.NewBusinessPartner
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import org.example.project.features.supplier.domain.models.SupplierRecord
import org.example.project.features.supplier.domain.repository.SupplierRepository

/**
 * Resolves an invoice's asserted seller to a creditor, in a fixed order of decreasing certainty:
 * **VAT ID → tax number → known IBAN → normalised name.**
 *
 * A VAT ID that matches nothing auto-creates a confirmed supplier: EN 16931 BT-31 is exact, so
 * structured invoices dedupe perfectly. Without one, an exact normalised-name hit links, and
 * anything else creates a **provisional** supplier for a human to confirm — auto-creating from a
 * bare OCR'd name is how "Metro AG", "METRO AG" and "Metro Ag" become three creditors.
 *
 * Resolution runs in **two stages**: the ladder finds the *company* (`business_partner`), and a
 * creditor role is then ensured on it. Splitting it that way is what lets an invoice from a firm we
 * already sell to attach a role to the existing company rather than mint a duplicate of it.
 *
 * Master data is never overwritten by an invoice. A resolved supplier keeps its own name and
 * address; only the IBAN set grows. Nor is an existing **link** overwritten: an invoice that already
 * carries a supplier is returned as-is, so re-resolving it is a read.
 *
 * **Never writes the invoice**; see `InvoiceSupplierAssignment`, which links the result. Runs inside the
 * caller's transaction (the repository opens none).
 */
class SupplierResolver(
    private val suppliers: SupplierRepository,
    private val partners: BusinessPartnerRepository,
) {
    fun resolve(facts: InvoiceSellerFacts): SupplierResolution {
        // A link, once made, is never silently replaced — the invariant lives here rather than at
        // the call sites, so a re-parse of an already-linked invoice (ParsedInvoiceWriter's update
        // leg) cannot move it to a different creditor behind an operator's back. The IBAN check
        // still runs: a re-issued invoice quoting a new bank account is exactly the case worth
        // reporting. Nothing is written.
        facts.linkedSupplierId?.let { linkedId ->
            val linked = checkNotNull(suppliers.findById(linkedId)) { "Linked supplier $linkedId not found" }
            return SupplierResolution(linked, created = false, ibanWasUnknown = ibanIsUnknownTo(linked, facts))
        }

        // Two stages. The party is the company; the creditor role is one direction of trade with it.
        // Where the party already exists as a debtor, this attaches a role instead of creating a
        // second company — which is the whole point of the model.
        val party = findParty(facts) ?: newPartyFrom(facts) ?: return SupplierResolution(null, false, false)
        val existingRole = suppliers.creditorRoleFor(party.id)
        val ibanWasUnknown = existingRole != null && ibanIsUnknownTo(existingRole, facts)

        val supplier =
            existingRole ?: suppliers.createCreditorRole(party.id, isProvisional = facts.sellerVatId.isNullOrBlank())

        facts.paymentIban?.takeIf { it.isNotBlank() }?.let {
            suppliers.registerBankAccount(supplier.partnerId, it, bic = null, invoiceId = facts.invoiceId)
        }

        return SupplierResolution(supplier, created = existingRole == null, ibanWasUnknown = ibanWasUnknown)
    }

    private fun ibanIsUnknownTo(
        supplier: SupplierRecord,
        facts: InvoiceSellerFacts,
    ): Boolean =
        !facts.paymentIban.isNullOrBlank() &&
            !suppliers.knowsIban(supplier.partnerId, facts.paymentIban)

    /**
     * VAT id, then tax number, then IBAN, then normalized name — asking "which company?" rather than
     * "which creditor?".
     *
     * The IBAN leg only ever *matches*; it never creates. A shared platform or factoring IBAN would
     * otherwise pull an invoice onto the wrong company.
     */
    private fun findParty(facts: InvoiceSellerFacts): BusinessPartnerRecord? =
        suppliers.findPartner(facts.sellerVatId, facts.sellerTaxNumber, name = null)
            ?: suppliers.findPartnerByIban(facts.paymentIban)
            ?: suppliers.findPartner(vatId = null, taxNumber = null, name = facts.sellerName)

    /**
     * Null when the invoice names no seller at all — there is nothing to create a company from. The
     * repository canonicalises the VAT id and tax number like every other writer of those columns: what an
     * invoice asserts is the rawest input we have, and the next invoice's lookup compares against it with
     * an exact `=`.
     */
    private fun newPartyFrom(facts: InvoiceSellerFacts): BusinessPartnerRecord? {
        val name = facts.sellerName?.takeIf { it.isNotBlank() } ?: return null
        return partners.create(
            NewBusinessPartner(
                // Single-shop assumption: this path has no shop to hand, so it takes the lowest one.
                shopId = checkNotNull(suppliers.firstShopId()) { "No shop configured" },
                name = name,
                // No legal name: EN 16931 gives one seller name (BT-27), so there is no second,
                // more formal name to carry here.
                vatId = facts.sellerVatId,
                taxNumber = facts.sellerTaxNumber,
                street = facts.sellerStreet,
                zip = facts.sellerZip,
                city = facts.sellerCity,
                country = facts.sellerCountry,
                email = facts.sellerEmail,
                phone = facts.sellerPhone,
            ),
        )
    }
}
