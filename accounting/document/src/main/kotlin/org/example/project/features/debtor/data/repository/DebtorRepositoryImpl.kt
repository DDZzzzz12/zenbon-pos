package org.example.project.features.debtor.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.core.domain.enums.salesinvoice.EInvoiceFormatPreference
import org.example.project.db.DatabaseEngine
import org.example.project.features.debtor.domain.models.DebtorRecord
import org.example.project.features.debtor.domain.models.DebtorRoleChange
import org.example.project.features.debtor.domain.models.NewDebtor
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.partner.data.repository.businessPartnerRecordOf
import org.example.project.features.partner.data.repository.canonicalVatId
import org.example.project.features.partner.domain.models.PartnerIdentityChange
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid

/**
 * [DebtorRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction. `created_at`
 * and `updated_at` are stamped from [clock]; [create] reads the stored row back.
 *
 * Identity lives on the party alone, so every party write — the new party of [create], the identity half of
 * [update] — goes through [partners], which owns the **one** canonicalisation of a party's identity (trim,
 * blank → null, canonical VAT id and tax number, `normalized_name` from the creditor-side normalizer). A second
 * copy here is how the debtor and creditor paths once drifted apart and duplicated a company that held both
 * roles. The role row holds only debtor-specific fields; their text values are trimmed with blank → null here.
 * `IN` lists are chunked at [IN_LIST_CHUNK] ids.
 */
@OptIn(ExperimentalUuidApi::class)
class DebtorRepositoryImpl(
    private val engine: DatabaseEngine,
    private val clock: () -> LocalDateTime,
    private val partners: BusinessPartnerRepository,
) : DebtorRepository {
    private val queries = AccountingDatabases.create(engine.driver).debtorQueries

    override fun create(debtor: NewDebtor): DebtorRecord {
        // Checked before the party is written, so a blank name fails fast rather than leaving an orphan party.
        requireName(debtor.party.name)
        val party = partners.create(debtor.party)
        queries.insertDebtor(
            shopId = party.shopId,
            partnerId = party.id,
            debtorNo = debtor.debtorNo.trimmedOrNull(),
            defaultRevenueAccountNo = debtor.defaultRevenueAccountNo.trimmedOrNull(),
            defaultBuCode = debtor.defaultBuCode.trimmedOrNull(),
            paymentTermsDays = debtor.paymentTermsDays?.toLong(),
            notes = debtor.notes?.takeIf { it.isNotBlank() },
            einvoiceFormat = debtor.einvoiceFormat.name,
            createdAt = clock(),
        )
        return checkNotNull(findById(engine.sql.lastInsertId())) { "Inserted debtor not found" }
    }

    override fun findById(id: Long): DebtorRecord? = queries.selectById(id, ::toDebtorRecord).executeAsOneOrNull()

    /**
     * The debtor whose **company** carries this VAT id. The key is canonicalised with the function the party
     * writes use, so the exact comparison finds what they stored.
     */
    override fun findByVatId(vatId: String?): DebtorRecord? {
        val key = canonicalVatId(vatId) ?: return null
        return queries.selectByVatId(key, ::toDebtorRecord).executeAsOneOrNull()
    }

    override fun findByDebtorNo(debtorNo: String?): DebtorRecord? {
        val key = debtorNo.trimmedOrNull() ?: return null
        return queries.selectByDebtorNo(key, ::toDebtorRecord).executeAsOneOrNull()
    }

    override fun listActive(): List<DebtorRecord> = queries.selectActive(::toDebtorRecord).executeAsList()

    override fun findByPartnerId(partnerId: Long): DebtorRecord? = queries.selectByPartnerId(partnerId, ::toDebtorRecord).executeAsOneOrNull()

    override fun debtorRolesFor(partnerIds: Collection<Long>): Map<Long, DebtorRecord> =
        partnerIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectByPartnerIds(chunk, ::toDebtorRecord).executeAsList() }
            .sortedBy { it.id }
            .associateBy { it.partnerId }

    override fun movePartner(
        debtorId: Long,
        partnerId: Long,
    ) {
        queries.movePartner(partnerId = partnerId, updatedAt = clock(), id = debtorId)
    }

    override fun update(
        id: Long,
        identity: PartnerIdentityChange,
        role: DebtorRoleChange,
    ) {
        requireName(identity.name)
        val partnerId = requireNotNull(findById(id)) { "Debtor $id not found" }.partnerId
        // The party carries the identity, so an edit has to reach it — and only it.
        partners.updateIdentity(partnerId, identity)
        queries.updateRole(
            debtorNo = role.debtorNo.trimmedOrNull(),
            paymentTermsDays = role.paymentTermsDays?.toLong(),
            defaultRevenueAccountNo = role.defaultRevenueAccountNo.trimmedOrNull(),
            defaultBuCode = role.defaultBuCode.trimmedOrNull(),
            notes = role.notes.trimmedOrNull(),
            isActive = role.isActive,
            einvoiceFormat = role.einvoiceFormat.name,
            updatedAt = clock(),
            id = id,
        )
    }

    override fun list(
        activeOnly: Boolean,
        search: String?,
        limit: Int,
        offset: Long,
    ): List<DebtorRecord> =
        queries
            .selectPage(activeParam(activeOnly), searchPattern(search), limit.toLong(), offset, ::toDebtorRecord)
            .executeAsList()

    override fun count(
        activeOnly: Boolean,
        search: String?,
    ): Long = queries.countFiltered(activeParam(activeOnly), searchPattern(search)).executeAsOne()

    override fun salesInvoiceCount(debtorId: Long): Long = queries.countSalesInvoices(debtorId).executeAsOne()

    override fun delete(id: Long) {
        queries.delete(id)
    }

    override fun debtorNoIsTaken(debtorNo: String): Boolean = findByDebtorNo(debtorNo) != null

    private fun requireName(name: String) = require(name.isNotBlank()) { "Debtor name must not be blank" }

    /** The active-only filter as the queries take it: `'Y'` or NULL. */
    private fun activeParam(activeOnly: Boolean): String? = if (activeOnly) "Y" else null

    /**
     * The search as a lower-cased `LIKE` pattern, or NULL. A blank term is **not** a filter: the trim-to-null is
     * what stops an empty search box from emptying the list. City is searchable because an operator often
     * remembers where a customer is before what they are called.
     */
    private fun searchPattern(search: String?): String? = search.trimmedOrNull()?.let { "%${it.lowercase()}%" }

    private fun String?.trimmedOrNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

    @Suppress("LongParameterList")
    private fun toDebtorRecord(
        id: Long,
        shopId: Long,
        partnerId: Long,
        customerId: Uuid?,
        debtorNo: String?,
        defaultRevenueAccountNo: String?,
        defaultBuCode: String?,
        paymentTermsDays: Long?,
        isActive: Boolean,
        notes: String?,
        einvoiceFormat: String,
        createdAt: LocalDateTime,
        updatedAt: LocalDateTime?,
        partyId: Long,
        partyShopId: Long,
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
        partyIsActive: Boolean,
        partyNotes: String?,
        partyCreatedAt: LocalDateTime,
        partyUpdatedAt: LocalDateTime?,
    ) = DebtorRecord(
        id = id,
        shopId = shopId,
        partnerId = partnerId,
        customerId = customerId?.toJavaUuid(),
        debtorNo = debtorNo,
        defaultRevenueAccountNo = defaultRevenueAccountNo,
        defaultBuCode = defaultBuCode,
        paymentTermsDays = paymentTermsDays?.toInt(),
        isActive = isActive,
        notes = notes,
        einvoiceFormat = EInvoiceFormatPreference.valueOf(einvoiceFormat),
        createdAt = createdAt,
        updatedAt = updatedAt,
        party =
            businessPartnerRecordOf(
                partyId,
                partyShopId,
                name,
                legalName,
                vatId,
                taxNumber,
                street,
                zip,
                city,
                country,
                email,
                phone,
                normalizedName,
                mergedIntoPartnerId,
                partyIsActive,
                partyNotes,
                partyCreatedAt,
                partyUpdatedAt,
            ),
    )

    private companion object {
        const val IN_LIST_CHUNK = 500
    }
}
