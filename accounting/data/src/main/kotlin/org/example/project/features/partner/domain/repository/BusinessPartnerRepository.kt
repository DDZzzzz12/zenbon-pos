package org.example.project.features.partner.domain.repository

import org.example.project.features.partner.domain.models.BusinessPartnerRecord
import org.example.project.features.partner.domain.models.NewBusinessPartner
import org.example.project.features.partner.domain.models.PartnerIdentityChange
import org.example.project.features.partner.domain.models.PartnerRoleFlags

/**
 * One group of parties that are probably the same company.
 *
 * [key] is what they agree on — a canonical VAT id, or a normalized name — so a reviewer can see
 * *why* they were put together rather than being asked to trust the grouping.
 *
 * Shares a file with the interface it is returned from, the way `RefreshTokenRow` sits beside
 * `RefreshTokenRepository`: a value type with no behaviour, meaningful only as that return.
 */
data class PartnerDuplicateGroup(
    val key: String,
    val partners: List<BusinessPartnerRecord>,
)

/**
 * Party reads and every party write: creating a party, editing its identity and the merge pointer. Plain
 * data access: it **never opens a transaction**, so callers run it inside their own.
 *
 * The one place a party's identity keys are canonicalised on the way in — `normalized_name` derived from
 * the name, VAT id and tax number canonical with blank → null — for both roles: the creditor path
 * (`SupplierRepository.create`, the resolver, the supplier edit) and the debtor path write through here, so
 * the two cannot drift apart.
 */
interface BusinessPartnerRepository {
    /** Creates a party without any role and returns the stored row. */
    fun create(party: NewBusinessPartner): BusinessPartnerRecord

    /** Rewrites the party's identity columns (canonicalised as on [create]) and stamps `updated_at`. */
    fun updateIdentity(
        partnerId: Long,
        change: PartnerIdentityChange,
    )

    /** The party with this id, merged or not; null when it does not exist. */
    fun findById(id: Long): BusinessPartnerRecord?

    /**
     * The party with this id, following [BusinessPartnerRecord.mergedIntoPartnerId] to the survivor.
     *
     * A merge keeps the losing row, so a bookmarked URL, an older client or a re-run export can
     * still address it. Following the pointer answers with the company they meant instead of an
     * empty shell. Returns null when the id does not exist. At most 16 hops are followed, so a cycle
     * (which the schema does not prevent) ends rather than hanging the request.
     */
    fun findByIdFollowingMerges(id: Long): BusinessPartnerRecord?

    /**
     * Parties that are probably the same company, grouped by what they agree on.
     *
     * Already-merged parties are excluded: they have been dealt with, and offering them again would
     * make the list never empty.
     *
     * [limit] caps the number of **groups**, not the number of parties in them — a group is the unit
     * a reviewer acts on, so half a group would be worse than none.
     */
    fun findDuplicateGroups(limit: Int): List<PartnerDuplicateGroup>

    /** The live (unmerged) parties of this shop, in id order. */
    fun listLiveByShop(shopId: Long): List<BusinessPartnerRecord>

    /** Points [losingId] at [survivorId] (`merged_into_partner_id`) and stamps `updated_at`. */
    fun markMerged(
        losingId: Long,
        survivorId: Long,
    )

    /**
     * The roles each of these parties carries, keyed by partner id. Every requested id is a key; one
     * with no role (or no row) maps to [PartnerRoleFlags.NONE].
     */
    fun roleFlagsFor(partnerIds: Collection<Long>): Map<Long, PartnerRoleFlags>
}
