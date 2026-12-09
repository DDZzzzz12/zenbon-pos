package org.example.project.features.partner.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.core.utils.TaxNumberFormat
import org.example.project.core.utils.VatIdFormat
import org.example.project.db.DatabaseEngine
import org.example.project.features.partner.domain.models.BusinessPartnerRecord
import org.example.project.features.partner.domain.models.NewBusinessPartner
import org.example.project.features.partner.domain.models.PartnerIdentityChange
import org.example.project.features.partner.domain.models.PartnerRoleFlags
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import org.example.project.features.partner.domain.repository.PartnerDuplicateGroup
import org.example.project.features.supplier.data.service.normalizeSupplierName

/**
 * [BusinessPartnerRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 * `created_at` and `updated_at` are stamped from [clock]; [create] reads the stored row back. `IN` lists are
 * chunked at [IN_LIST_CHUNK] ids.
 */
class BusinessPartnerRepositoryImpl(
    private val engine: DatabaseEngine,
    private val clock: () -> LocalDateTime,
) : BusinessPartnerRepository {
    private val queries = AccountingDatabases.create(engine.driver).businessPartnerQueries

    override fun create(party: NewBusinessPartner): BusinessPartnerRecord {
        val identity =
            canonicalIdentity(
                PartnerIdentityChange(
                    party.name,
                    party.legalName,
                    party.vatId,
                    party.taxNumber,
                    party.street,
                    party.zip,
                    party.city,
                    party.country,
                    party.email,
                    party.phone,
                ),
            )
        queries.insert(
            name = identity.name,
            shopId = party.shopId,
            legalName = identity.legalName,
            vatId = identity.vatId,
            taxNumber = identity.taxNumber,
            street = identity.street,
            zip = identity.zip,
            city = identity.city,
            country = identity.country,
            email = identity.email,
            phone = identity.phone,
            normalizedName = normalizeSupplierName(identity.name),
            createdAt = clock(),
        )
        return checkNotNull(findById(engine.sql.lastInsertId())) { "Inserted party not found" }
    }

    override fun updateIdentity(
        partnerId: Long,
        change: PartnerIdentityChange,
    ) {
        val identity = canonicalIdentity(change)
        queries.updateIdentity(
            name = identity.name,
            normalizedName = normalizeSupplierName(identity.name),
            legalName = identity.legalName,
            vatId = identity.vatId,
            taxNumber = identity.taxNumber,
            street = identity.street,
            zip = identity.zip,
            city = identity.city,
            country = identity.country,
            email = identity.email,
            phone = identity.phone,
            updatedAt = clock(),
            id = partnerId,
        )
    }

    override fun findById(id: Long): BusinessPartnerRecord? = queries.selectById(id, ::businessPartnerRecordOf).executeAsOneOrNull()

    override fun findByIdFollowingMerges(id: Long): BusinessPartnerRecord? {
        // Bounded rather than `while (merged != null)`: a merge chain is normally one hop, and a
        // cycle -- which the schema does not prevent -- would otherwise hang the request thread.
        var current = findById(id) ?: return null
        repeat(MAX_MERGE_HOPS) {
            val next = current.mergedIntoPartnerId?.let(::findById) ?: return current
            current = next
        }
        return current
    }

    override fun findDuplicateGroups(limit: Int): List<PartnerDuplicateGroup> {
        // Ordered by id in the query, so both the order of the groups and the order inside one are
        // stable -- a truncating `limit` would otherwise be arbitrary about which groups it drops.
        val live = queries.selectLive(::businessPartnerRecordOf).executeAsList()

        // Grouped in Kotlin rather than SQL. The set is small -- master data, one row per company we
        // deal with -- and a self-join with two OR-ed keys is markedly harder to read than this for
        // a table that will not reach four figures.
        val byVatId = live.filter { !it.vatId.isNullOrBlank() }.groupBy { it.vatId!! }
        val byName = live.filter { it.normalizedName.isNotBlank() }.groupBy { it.normalizedName }

        val groups = mutableListOf<PartnerDuplicateGroup>()
        val alreadyGrouped = mutableSetOf<Long>()

        // VAT id first: it is the stronger signal, so when a pair agrees on both, the group is
        // reported under the reason a reviewer should weigh.
        for ((key, members) in byVatId) {
            if (members.size < 2) continue
            groups += PartnerDuplicateGroup(key, members)
            members.forEach { alreadyGrouped += it.id }
        }
        for ((key, members) in byName) {
            if (members.size < 2) continue
            if (members.all { it.id in alreadyGrouped }) continue
            groups += PartnerDuplicateGroup(key, members)
            members.forEach { alreadyGrouped += it.id }
        }
        return groups.take(limit)
    }

    override fun listLiveByShop(shopId: Long): List<BusinessPartnerRecord> = queries.selectLiveByShop(shopId, ::businessPartnerRecordOf).executeAsList()

    override fun markMerged(
        losingId: Long,
        survivorId: Long,
    ) {
        queries.markMerged(survivorId = survivorId, updatedAt = clock(), id = losingId)
    }

    override fun roleFlagsFor(partnerIds: Collection<Long>): Map<Long, PartnerRoleFlags> {
        val chunks = partnerIds.distinct().chunked(IN_LIST_CHUNK)
        val creditors = chunks.flatMapTo(HashSet()) { queries.selectCreditorPartnerIds(it).executeAsList() }
        val debtors = chunks.flatMapTo(HashSet()) { queries.selectDebtorPartnerIds(it).executeAsList() }
        return partnerIds.distinct().associateWith { PartnerRoleFlags(hasCreditorRole = it in creditors, hasDebtorRole = it in debtors) }
    }

    /**
     * The one canonicalisation of a party's identity, shared by every write ([create], [updateIdentity])
     * and so by both roles: the name trimmed; every other text field trimmed with blank → null; the VAT id
     * and tax number canonical with blank → null. `normalized_name` is then derived from the trimmed name.
     * The lookups compare the keys with an exact `=`, so "DE 123 456 789" typed off a letterhead must meet
     * the "DE123456789" a structured invoice asserts, or the company is created twice; and a blank street
     * must be NULL whichever role's screen saved it, or the two roles render one company differently.
     */
    private fun canonicalIdentity(change: PartnerIdentityChange): PartnerIdentityChange =
        PartnerIdentityChange(
            name = change.name.trim(),
            legalName = change.legalName.trimmedOrNull(),
            vatId = canonicalVatId(change.vatId),
            taxNumber = canonicalTaxNumber(change.taxNumber),
            street = change.street.trimmedOrNull(),
            zip = change.zip.trimmedOrNull(),
            city = change.city.trimmedOrNull(),
            country = change.country.trimmedOrNull(),
            email = change.email.trimmedOrNull(),
            phone = change.phone.trimmedOrNull(),
        )

    private fun String?.trimmedOrNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

    private companion object {
        /** A merge chain is one hop in practice; this only bounds a cycle the schema allows. */
        const val MAX_MERGE_HOPS = 16

        const val IN_LIST_CHUNK = 500
    }
}

/**
 * A VAT id as `business_partner.vat_id` stores it: canonical, blank → null. Used by the party writes above and
 * by every lookup that compares against the column (`SupplierRepositoryImpl`), so a key is canonicalised the
 * same way on the way in and on the way out.
 */
internal fun canonicalVatId(vatId: String?): String? = vatId?.let { VatIdFormat.canonical(it) }?.takeIf { it.isNotBlank() }

/** A tax number as `business_partner.tax_number` stores it: canonical, blank → null. See [canonicalVatId]. */
internal fun canonicalTaxNumber(taxNumber: String?): String? = taxNumber?.let { TaxNumberFormat.canonical(it) }?.takeIf { it.isNotBlank() }

/**
 * The one row → [BusinessPartnerRecord] mapper, for every query that selects the eighteen `business_partner`
 * columns in table order — this file's reads and the party half of `SupplierRepositoryImpl`'s joined rows.
 */
@Suppress("LongParameterList")
internal fun businessPartnerRecordOf(
    id: Long,
    shopId: Long,
    name: String,
    legalName: String?,
    vatId: String?,
    taxNumber: String?,
    street: String?,
    zip: String?,
    city: String?,
    country: String?,
    email: String?,
    phone: String?,
    normalizedName: String,
    mergedIntoPartnerId: Long?,
    isActive: Boolean,
    notes: String?,
    createdAt: LocalDateTime,
    updatedAt: LocalDateTime?,
) = BusinessPartnerRecord(
    id = id,
    shopId = shopId,
    name = name,
    legalName = legalName,
    vatId = vatId,
    taxNumber = taxNumber,
    street = street,
    zip = zip,
    city = city,
    country = country,
    email = email,
    phone = phone,
    normalizedName = normalizedName,
    mergedIntoPartnerId = mergedIntoPartnerId,
    isActive = isActive,
    notes = notes,
    createdAt = createdAt,
    updatedAt = updatedAt,
)
