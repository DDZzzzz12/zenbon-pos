package org.example.project.features.supplier.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.db.DatabaseEngine
import org.example.project.features.allocation.domain.service.OpenResidual
import org.example.project.features.partner.data.repository.businessPartnerRecordOf
import org.example.project.features.partner.data.repository.canonicalTaxNumber
import org.example.project.features.partner.data.repository.canonicalVatId
import org.example.project.features.partner.domain.models.BusinessPartnerRecord
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import org.example.project.features.supplier.data.service.normalizeSupplierName
import org.example.project.features.supplier.domain.models.NewSupplier
import org.example.project.features.supplier.domain.models.SupplierBankAccountRecord
import org.example.project.features.supplier.domain.models.SupplierRecord
import org.example.project.features.supplier.domain.models.SupplierRoleChange
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.features.supplier.domain.repository.SupplierSort
import org.example.project.money.Decimal
import java.math.BigDecimal

/**
 * [SupplierRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 * `created_at` and `updated_at` are stamped from [clock]; inserts read the stored row back. The party half
 * of [create] goes through [partners], which owns the one canonicalisation of a party's identity keys; the
 * lookups here canonicalise their key with the same functions.
 *
 * The two money aggregates are **reduced in Kotlin**: the shared queries return the detail rows, and the
 * residual rule ([OpenResidual.invoiceOpen]) and the sums run in [Decimal]. `IN` lists are chunked at
 * [IN_LIST_CHUNK] ids.
 */
class SupplierRepositoryImpl(
    private val engine: DatabaseEngine,
    private val clock: () -> LocalDateTime,
    private val partners: BusinessPartnerRepository,
) : SupplierRepository {
    private val database = AccountingDatabases.create(engine.driver)
    private val queries = database.supplierQueries
    private val bankAccounts = database.supplierBankAccountQueries
    private val aggregates = database.supplierAggregatesQueries

    override fun firstShopId(): Long? = queries.selectFirstShopId().executeAsOneOrNull()

    override fun create(supplier: NewSupplier): SupplierRecord {
        // A creditor without a party has no identity to carry, so the party is written first, in the
        // caller's transaction, and the role row holds only creditor-specific fields.
        val party = partners.create(supplier.party)
        queries.insertSupplier(
            partnerId = party.id,
            creditorNo = supplier.creditorNo,
            sepaCreditorId = supplier.sepaCreditorId,
            defaultAccountNo = supplier.defaultAccountNo,
            defaultBuCode = supplier.defaultBuCode,
            defaultCostCenter = supplier.defaultCostCenter,
            paymentTermsDays = supplier.paymentTermsDays?.toLong(),
            isProvisional = supplier.isProvisional,
            notes = supplier.notes,
            createdAt = clock(),
        )
        return checkNotNull(findById(engine.sql.lastInsertId())) { "Inserted supplier not found" }
    }

    override fun createCreditorRole(
        partnerId: Long,
        isProvisional: Boolean,
    ): SupplierRecord {
        queries.insertSupplier(
            partnerId = partnerId,
            creditorNo = null,
            sepaCreditorId = null,
            defaultAccountNo = null,
            defaultBuCode = null,
            defaultCostCenter = null,
            paymentTermsDays = null,
            isProvisional = isProvisional,
            notes = null,
            createdAt = clock(),
        )
        return checkNotNull(findById(engine.sql.lastInsertId())) { "Inserted supplier not found" }
    }

    override fun findById(id: Long): SupplierRecord? = queries.selectSupplierById(id, ::toSupplierRecord).executeAsOneOrNull()

    override fun findByVatId(vatId: String?): SupplierRecord? {
        // Canonicalised on the way in too: the stored key is canonical, so a raw search string would miss it.
        val key = canonicalVatId(vatId) ?: return null
        return queries.selectSupplierByVatId(key, ::toSupplierRecord).executeAsOneOrNull()
    }

    override fun findPartner(
        vatId: String?,
        taxNumber: String?,
        name: String?,
    ): BusinessPartnerRecord? {
        canonicalVatId(vatId)?.let { key ->
            queries.selectPartyByVatIdPreferringCreditor(key, ::businessPartnerRecordOf).executeAsOneOrNull()?.let { return it }
        }
        canonicalTaxNumber(taxNumber)?.let { key ->
            queries.selectPartyByTaxNumberPreferringCreditor(key, ::businessPartnerRecordOf).executeAsOneOrNull()?.let { return it }
        }
        val normalized = name?.takeIf { it.isNotBlank() }?.let { normalizeSupplierName(it) }?.takeIf { it.isNotBlank() } ?: return null
        return queries.selectPartyByNormalizedNamePreferringCreditor(normalized, ::businessPartnerRecordOf).executeAsOneOrNull()
    }

    /**
     * The fourth way in, which bypasses the creditor preference, so it carries the merge exclusion itself.
     * In a consistent database a merged party owns no accounts (a merge re-points them); the guard covers
     * a row left behind by a partial merge.
     */
    override fun findPartnerByIban(iban: String?): BusinessPartnerRecord? {
        val key = iban?.takeIf { it.isNotBlank() } ?: return null
        return queries
            .selectPartyByIban(key, ::businessPartnerRecordOf)
            .executeAsOneOrNull()
            ?.takeIf { it.mergedIntoPartnerId == null }
    }

    override fun creditorRoleFor(partnerId: Long): SupplierRecord? = queries.selectSupplierByPartnerId(partnerId, ::toSupplierRecord).executeAsOneOrNull()

    override fun creditorRolesFor(partnerIds: Collection<Long>): Map<Long, SupplierRecord> =
        chunked(partnerIds)
            .flatMap { chunk -> queries.selectSuppliersByPartnerIds(chunk, ::toSupplierRecord).executeAsList() }
            .sortedBy { it.id }
            .associateBy { it.partnerId }

    override fun updateRole(
        id: Long,
        change: SupplierRoleChange,
    ) {
        queries.updateSupplierRole(
            creditorNo = change.creditorNo,
            sepaCreditorId = change.sepaCreditorId,
            defaultAccountNo = change.defaultAccountNo,
            defaultBuCode = change.defaultBuCode,
            defaultCostCenter = change.defaultCostCenter,
            paymentTermsDays = change.paymentTermsDays?.toLong(),
            notes = change.notes,
            isActive = change.isActive,
            isProvisional = change.isProvisional,
            updatedAt = clock(),
            id = id,
        )
    }

    override fun movePartner(
        supplierId: Long,
        partnerId: Long,
    ) {
        queries.movePartner(partnerId = partnerId, updatedAt = clock(), id = supplierId)
    }

    override fun moveBankAccounts(
        fromPartnerId: Long,
        toPartnerId: Long,
    ) {
        // Duplicates first: the survivor's copy stays, and the move below would otherwise hit the
        // (partner_id, iban) unique index.
        bankAccounts.deleteDuplicatesOf(fromPartnerId = fromPartnerId, toPartnerId = toPartnerId)
        bankAccounts.moveAll(toPartnerId = toPartnerId, fromPartnerId = fromPartnerId)
    }

    override fun list(
        provisionalOnly: Boolean,
        search: String?,
        sort: SupplierSort,
        ascending: Boolean,
        ytdSince: LocalDateTime?,
        limit: Int,
        offset: Long,
    ): List<SupplierRecord> {
        val p = provisionalParam(provisionalOnly)
        val s = searchPattern(search)
        return when {
            sort == SupplierSort.OPEN_TOTAL -> sortedByTotal(p, s, ascending, limit, offset) { openTotalsFor(it) }
            // Falling back to name rather than throwing: an ordering is a presentation choice, and a caller
            // that forgot the boundary should get a readable list, not a 500.
            sort == SupplierSort.YTD_SPEND && ytdSince != null ->
                sortedByTotal(p, s, ascending, limit, offset) { ytdSpendFor(it, ytdSince) }
            else -> page(p, s, sort, ascending, limit.toLong(), offset)
        }
    }

    override fun count(
        provisionalOnly: Boolean,
        search: String?,
    ): Long = queries.countFiltered(provisionalParam(provisionalOnly), searchPattern(search)).executeAsOne()

    override fun registerBankAccount(
        partnerId: Long,
        iban: String,
        bic: String?,
        invoiceId: Long?,
    ) {
        if (iban.isBlank() || knowsIban(partnerId, iban)) return
        bankAccounts.insertBankAccount(partnerId = partnerId, iban = iban, bic = bic, firstSeenOnInvoiceId = invoiceId)
    }

    override fun knowsIban(
        partnerId: Long,
        iban: String?,
    ): Boolean {
        val key = iban?.takeIf { it.isNotBlank() } ?: return false
        return bankAccounts.countByPartnerAndIban(partnerId, key).executeAsOne() > 0
    }

    override fun bankAccountsFor(partnerIds: Collection<Long>): Map<Long, List<SupplierBankAccountRecord>> =
        chunked(partnerIds)
            .flatMap { chunk -> bankAccounts.selectByPartnerIds(chunk, ::toBankAccountRecord).executeAsList() }
            .sortedBy { it.id }
            .groupBy { it.partnerId }

    override fun openTotalsFor(supplierIds: List<Long>): Map<Long, BigDecimal> =
        sumBySupplier(supplierIds) { chunk ->
            aggregates
                .selectOpenInvoiceAmounts(chunk) { supplierId, open, due, gross -> supplierId to OpenResidual.invoiceOpen(open, due, gross) }
                .executeAsList()
        }

    override fun ytdSpendFor(
        supplierIds: List<Long>,
        since: LocalDateTime,
    ): Map<Long, BigDecimal> =
        sumBySupplier(supplierIds) { chunk ->
            aggregates
                .selectYtdAllocationAmounts(chunk, since) { supplierId, amount -> supplierId to amount }
                .executeAsList()
        }

    /**
     * Every filtered supplier, ordered by [totals] (absent = zero) **before** paging. The stable sort
     * keeps the query's name-then-id order for ties, in both directions.
     */
    @Suppress("LongParameterList")
    private fun sortedByTotal(
        provisionalOnly: String?,
        pattern: String?,
        ascending: Boolean,
        limit: Int,
        offset: Long,
        totals: (List<Long>) -> Map<Long, BigDecimal>,
    ): List<SupplierRecord> {
        val all = queries.selectAllFiltered(provisionalOnly, pattern, ::toSupplierRecord).executeAsList()
        val byId = totals(all.map { it.id })
        val key: (SupplierRecord) -> BigDecimal = { byId[it.id] ?: BigDecimal.ZERO }
        val sorted = if (ascending) all.sortedBy(key) else all.sortedByDescending(key)
        return sorted.drop(offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).take(limit)
    }

    /** One fixed query per non-aggregate ordering (YTD without a boundary orders by name). */
    @Suppress("LongParameterList")
    private fun page(
        p: String?,
        s: String?,
        sort: SupplierSort,
        ascending: Boolean,
        limit: Long,
        offset: Long,
    ): List<SupplierRecord> {
        val query =
            when (sort) {
                SupplierSort.NAME, SupplierSort.YTD_SPEND, SupplierSort.OPEN_TOTAL ->
                    if (ascending) {
                        queries.selectPageByNameAsc(p, s, limit, offset, ::toSupplierRecord)
                    } else {
                        queries.selectPageByNameDesc(p, s, limit, offset, ::toSupplierRecord)
                    }
                SupplierSort.VAT_ID ->
                    if (ascending) {
                        queries.selectPageByVatIdAsc(p, s, limit, offset, ::toSupplierRecord)
                    } else {
                        queries.selectPageByVatIdDesc(p, s, limit, offset, ::toSupplierRecord)
                    }
                SupplierSort.CREDITOR_NO ->
                    if (ascending) {
                        queries.selectPageByCreditorNoAsc(p, s, limit, offset, ::toSupplierRecord)
                    } else {
                        queries.selectPageByCreditorNoDesc(p, s, limit, offset, ::toSupplierRecord)
                    }
                SupplierSort.STATUS ->
                    if (ascending) {
                        queries.selectPageByStatusAsc(p, s, limit, offset, ::toSupplierRecord)
                    } else {
                        queries.selectPageByStatusDesc(p, s, limit, offset, ::toSupplierRecord)
                    }
            }
        return query.executeAsList()
    }

    /** The provisional-only filter as the queries take it: `'Y'` or NULL. */
    private fun provisionalParam(provisionalOnly: Boolean): String? = if (provisionalOnly) "Y" else null

    /**
     * The search as a lower-cased `LIKE` pattern, or NULL. A blank term is **not** a filter: the
     * trim-to-null is what stops an empty search box from emptying the list. The term is matched against
     * the raw name rather than `normalized_name`, because normalisation strips legal forms and "GmbH" would
     * then match nothing while the operator is looking straight at it.
     */
    private fun searchPattern(search: String?): String? = search?.trim()?.takeIf { it.isNotEmpty() }?.let { "%${it.lowercase()}%" }

    /** Sums [rows] per supplier in [Decimal]; a supplier without a qualifying row is absent. */
    private fun sumBySupplier(
        supplierIds: List<Long>,
        rows: (List<Long>) -> List<Pair<Long?, Decimal?>>,
    ): Map<Long, BigDecimal> {
        val sums = LinkedHashMap<Long, Decimal>()
        chunked(supplierIds).forEach { chunk ->
            rows(chunk).forEach { (supplierId, amount) ->
                if (supplierId != null && amount != null) sums[supplierId] = (sums[supplierId] ?: Decimal.ZERO) + amount
            }
        }
        return sums.mapValues { (_, sum) -> BigDecimal(sum.toPlainString()) }
    }

    private fun chunked(ids: Collection<Long>): List<List<Long>> = ids.distinct().chunked(IN_LIST_CHUNK)

    @Suppress("LongParameterList")
    private fun toSupplierRecord(
        id: Long,
        partnerId: Long,
        creditorNo: String?,
        sepaCreditorId: String?,
        defaultAccountNo: String?,
        defaultBuCode: String?,
        defaultCostCenter: String?,
        paymentTermsDays: Long?,
        isProvisional: Boolean,
        isActive: Boolean,
        notes: String?,
        createdAt: LocalDateTime,
        updatedAt: LocalDateTime?,
        partyId: Long,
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
        partyIsActive: Boolean,
        partyNotes: String?,
        partyCreatedAt: LocalDateTime,
        partyUpdatedAt: LocalDateTime?,
    ) = SupplierRecord(
        id = id,
        partnerId = partnerId,
        creditorNo = creditorNo,
        sepaCreditorId = sepaCreditorId,
        defaultAccountNo = defaultAccountNo,
        defaultBuCode = defaultBuCode,
        defaultCostCenter = defaultCostCenter,
        paymentTermsDays = paymentTermsDays?.toInt(),
        isProvisional = isProvisional,
        isActive = isActive,
        notes = notes,
        createdAt = createdAt,
        updatedAt = updatedAt,
        party =
            businessPartnerRecordOf(
                partyId,
                shopId,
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

    @Suppress("LongParameterList")
    private fun toBankAccountRecord(
        id: Long,
        partnerId: Long,
        iban: String,
        bic: String?,
        firstSeenOnInvoiceId: Long?,
        verified: Boolean,
    ) = SupplierBankAccountRecord(id, partnerId, iban, bic, firstSeenOnInvoiceId, verified)

    private companion object {
        const val IN_LIST_CHUNK = 500
    }
}
