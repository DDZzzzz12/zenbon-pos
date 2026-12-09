package org.example.project.features.debtor.domain.repository

import org.example.project.features.debtor.domain.models.DebtorRecord
import org.example.project.features.debtor.domain.models.DebtorRoleChange
import org.example.project.features.debtor.domain.models.NewDebtor
import org.example.project.features.partner.domain.models.PartnerIdentityChange

/**
 * Customers we invoice: the `debtor` role and, through `BusinessPartnerRepository`, its party. Plain data
 * access: it **never opens a transaction**, so callers run it inside their own. Every read returns the role
 * with its party joined.
 *
 * VAT-id arguments may carry any spacing or case — they are canonicalised before comparing, because a VAT id
 * is printed grouped as often as not.
 */
interface DebtorRepository {
    /**
     * Creates a **new** party and its debtor role, in the caller's transaction, and returns the stored row.
     * Always a new party, even when one with the same VAT id exists: the debtor path never reuses a party.
     *
     * @throws IllegalArgumentException when the party's name is blank (nothing is written)
     */
    fun create(debtor: NewDebtor): DebtorRecord

    fun findById(id: Long): DebtorRecord?

    /** Null when [vatId] is null, blank, or matches nothing; otherwise the lowest debtor id on that VAT id. */
    fun findByVatId(vatId: String?): DebtorRecord?

    /** Null when [debtorNo] is null, blank, or matches nothing; otherwise the lowest debtor id with that number. */
    fun findByDebtorNo(debtorNo: String?): DebtorRecord?

    /** The active debtors, ordered by the party's name, then id. */
    fun listActive(): List<DebtorRecord>

    /** The debtor role on this party, or null. Exact: `idx_debtor_partner_unique` allows one per party. */
    fun findByPartnerId(partnerId: Long): DebtorRecord?

    /** The debtor roles of these parties, keyed by partner id; a party without one is absent. */
    fun debtorRolesFor(partnerIds: Collection<Long>): Map<Long, DebtorRecord>

    /** Re-points debtor [debtorId] at party [partnerId] (the partner merge) and stamps `updated_at`. */
    fun movePartner(
        debtorId: Long,
        partnerId: Long,
    )

    /**
     * Replaces every editable field of debtor [id]: the party's identity ([identity], canonicalised as on
     * [create]) and the role columns ([role]); stamps both `updated_at`. A full replace, not a patch: an
     * omitted optional is written as null, mirroring `PUT /api/suppliers/{id}`.
     *
     * @throws IllegalArgumentException when the name is blank or [id] names no debtor (nothing is written)
     */
    fun update(
        id: Long,
        identity: PartnerIdentityChange,
        role: DebtorRoleChange,
    )

    /**
     * Debtors ordered by the party's name, then id. [search] matches name, city, VAT ID or debtor number
     * case-insensitively and is **ignored when blank**, so an emptied search box widens the list rather than
     * clearing it.
     *
     * Both narrowing arguments apply here rather than at the caller because the result is paged: a filter
     * applied after [limit] would hide every match past the first page.
     */
    fun list(
        activeOnly: Boolean = false,
        search: String? = null,
        limit: Int = 200,
        offset: Long = 0,
    ): List<DebtorRecord>

    /** Counts what [list] would return for the same two filters, ignoring paging. */
    fun count(
        activeOnly: Boolean = false,
        search: String? = null,
    ): Long

    /**
     * How many `sales_invoice` rows point at this debtor, **cancelled ones included** — those are retention
     * data under §147 AO exactly like the live ones.
     *
     * The service refuses a hard delete when this is non-zero; such a debtor is deactivated instead.
     */
    fun salesInvoiceCount(debtorId: Long): Long

    /** Removes the role row; its party stays. Callers must check [salesInvoiceCount] first — this does not. */
    fun delete(id: Long)

    /**
     * Whether [debtorNo] is already assigned.
     *
     * A released number is retired, never reused: reassigning 10247 to a second customer merges two debtors'
     * history in the tax advisor's books.
     */
    fun debtorNoIsTaken(debtorNo: String): Boolean
}
