package org.example.project.features.supplier.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.partner.domain.models.BusinessPartnerRecord
import org.example.project.features.supplier.domain.models.NewSupplier
import org.example.project.features.supplier.domain.models.SupplierBankAccountRecord
import org.example.project.features.supplier.domain.models.SupplierRecord
import org.example.project.features.supplier.domain.models.SupplierRoleChange
import java.math.BigDecimal

/**
 * Data access for creditor master data: the `supplier` role, the creditor side of `business_partner` and
 * the IBANs known for a party.
 *
 * Plain data access: it **never opens a transaction**, so callers run it inside their own. The party itself
 * is written through `BusinessPartnerRepository` — creating a role-less party and editing its identity
 * live there, and [create] delegates its party half to it — so VAT ids, tax numbers and `normalized_name`
 * are canonicalised in one place; lookups here canonicalise their key the same way.
 */
interface SupplierRepository {
    /** The shop a new party is filed under: the lowest shop id, null when no shop exists (single-shop assumption). */
    fun firstShopId(): Long?

    /**
     * Creates the party (through `BusinessPartnerRepository.create`) and its creditor role, in the caller's
     * transaction, and returns the stored supplier.
     */
    fun create(supplier: NewSupplier): SupplierRecord

    /** Adds a creditor role to an existing party, leaving the party's identity untouched. */
    fun createCreditorRole(
        partnerId: Long,
        isProvisional: Boolean,
    ): SupplierRecord

    fun findById(id: Long): SupplierRecord?

    /**
     * The creditor whose **company** carries this VAT id (spacing and case ignored). Null when [vatId] is
     * null or blank. `business_partner.vat_id` is deliberately not unique — duplicate parties exist until
     * a human merges them — so where several match, the lowest supplier id wins.
     */
    fun findByVatId(vatId: String?): SupplierRecord?

    /**
     * The party matching this invoice's seller, down the ladder: VAT id, then tax number, then normalized
     * name. The rungs are tried in order and the first hit wins, so a caller that wants only one of them
     * passes nulls for the rest.
     *
     * Separate from the supplier lookups because a party may exist with **no creditor role at all** — a
     * company we currently only sell to. None of the three columns is unique, so several parties can
     * answer one rung: this picks the party that **already carries a creditor role**, then the lowest id.
     * Handing the resolver the role-less twin would mint a second creditor for a company that already has
     * one. **Merged parties are never returned.**
     */
    fun findPartner(
        vatId: String?,
        taxNumber: String?,
        name: String?,
    ): BusinessPartnerRecord?

    /**
     * The party owning this IBAN (the lowest account id wins), or null. An IBAN belongs to the company, not
     * to one of its roles. Null, rather than the survivor, when that party has been merged: the caller
     * tries the remaining rungs instead of trusting a stale account row.
     */
    fun findPartnerByIban(iban: String?): BusinessPartnerRecord?

    /**
     * The creditor role on this party, or null when it has none yet. Exact rather than a pick-one:
     * `idx_supplier_partner_unique` says one creditor per company.
     */
    fun creditorRoleFor(partnerId: Long): SupplierRecord?

    /** The creditor roles of these parties, keyed by partner id; a party without one is absent. */
    fun creditorRolesFor(partnerIds: Collection<Long>): Map<Long, SupplierRecord>

    /** Rewrites the creditor-role columns and stamps `updated_at`. */
    fun updateRole(
        id: Long,
        change: SupplierRoleChange,
    )

    /** Re-points creditor role [supplierId] at party [partnerId] and stamps `updated_at` (a partner merge). */
    fun movePartner(
        supplierId: Long,
        partnerId: Long,
    )

    /**
     * Moves every IBAN known for [fromPartnerId] to [toPartnerId] (a partner merge). An IBAN [toPartnerId]
     * already holds is the same account and is **dropped** from [fromPartnerId] rather than moved —
     * `(partner_id, iban)` is unique, so moving it would fail.
     */
    fun moveBankAccounts(
        fromPartnerId: Long,
        toPartnerId: Long,
    )

    /**
     * Active suppliers. [provisionalOnly] narrows to the confirmation list; [search] matches name, VAT id
     * or creditor number case-insensitively and is **ignored when blank**, so an empty search box widens
     * the list back rather than emptying it.
     *
     * Both narrowing arguments apply here rather than on the caller's side because the result is paged: a
     * filter applied after [limit] would hide every match past the first page. Every ordering ends in the
     * supplier id; see [SupplierSort] for the aggregate orderings.
     */
    fun list(
        provisionalOnly: Boolean = false,
        search: String? = null,
        sort: SupplierSort = SupplierSort.NAME,
        ascending: Boolean = true,
        /**
         * The lower bound for [SupplierSort.YTD_SPEND]'s sum. Required only for that ordering — see
         * [SupplierSort.needsYtdBoundary]; every other sort ignores it, and without it YTD falls back to
         * name order.
         */
        ytdSince: LocalDateTime? = null,
        limit: Int = 200,
        offset: Long = 0,
    ): List<SupplierRecord>

    /** Counts what [list] would return for the same two filters, ignoring paging. */
    fun count(
        provisionalOnly: Boolean = false,
        search: String? = null,
    ): Long

    /**
     * Adds an IBAN to the party's known set, or returns quietly if it is blank or already there.
     * [invoiceId] records where it was first seen and is not overwritten on a repeat.
     */
    fun registerBankAccount(
        partnerId: Long,
        iban: String,
        bic: String?,
        invoiceId: Long?,
    )

    /** True when [iban] is already in this party's known set (exact match). Drives the fraud warning. */
    fun knowsIban(
        partnerId: Long,
        iban: String?,
    ): Boolean

    /** The known IBANs of these parties, keyed by partner id, each list in account id order. */
    fun bankAccountsFor(partnerIds: Collection<Long>): Map<Long, List<SupplierBankAccountRecord>>

    /**
     * Open total per supplier — the sum over each supplier's unpaid invoices of the first of
     * `open_amount`, `amount_due`, `tax_inclusive_total` that is set, where that value is positive. A
     * supplier with nothing open is absent from the map (the caller reads it as zero).
     */
    fun openTotalsFor(supplierIds: List<Long>): Map<Long, BigDecimal>

    /**
     * Year-to-date spend per supplier — the sum of `payment_allocation.amount` allocated to each
     * supplier's invoices (target kind `INVOICE`) on or after [since]. A supplier with no spend in the
     * window is absent from the map.
     */
    fun ytdSpendFor(
        supplierIds: List<Long>,
        since: LocalDateTime,
    ): Map<Long, BigDecimal>
}
