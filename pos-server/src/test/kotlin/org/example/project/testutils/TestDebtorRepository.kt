package org.example.project.testutils

import org.example.project.core.domain.enums.salesinvoice.EInvoiceFormatPreference
import org.example.project.database.DatabaseFactory
import org.example.project.features.debtor.data.repository.DebtorRepositoryImpl
import org.example.project.features.debtor.domain.models.DebtorRecord
import org.example.project.features.debtor.domain.models.DebtorRoleChange
import org.example.project.features.debtor.domain.models.NewDebtor
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.partner.domain.models.NewBusinessPartner
import org.example.project.features.partner.domain.models.PartnerIdentityChange
import org.example.project.utils.formatter.currentTimeStamp

/** The production [DebtorRepositoryImpl] over the engine, for tests that run inside `transaction {}`. */
fun testDebtorRepository() = DebtorRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp, testBusinessPartnerRepository())

/**
 * Creates a debtor with a new party under the lowest shop id (or [shopId]), as the tests' former
 * `create(shop, name, …)` did. Values are raw: the repository canonicalises them.
 */
@Suppress("LongParameterList")
fun DebtorRepository.createDebtor(
    name: String,
    legalName: String? = null,
    vatId: String? = null,
    taxNumber: String? = null,
    street: String? = null,
    zip: String? = null,
    city: String? = null,
    country: String? = null,
    email: String? = null,
    phone: String? = null,
    debtorNo: String? = null,
    einvoiceFormat: EInvoiceFormatPreference = EInvoiceFormatPreference.NONE,
    shopId: Long = checkNotNull(testShopInfoRepository().first()) { "No shop configured" }.shopId,
): DebtorRecord =
    create(
        NewDebtor(
            party =
                NewBusinessPartner(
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
                ),
            debtorNo = debtorNo,
            einvoiceFormat = einvoiceFormat,
        ),
    )

/** Rewrites the role columns of [debtor] through [change] applied to its current values; returns the stored row. */
fun DebtorRepository.updateRoleOf(
    debtor: DebtorRecord,
    change: (DebtorRoleChange) -> DebtorRoleChange,
): DebtorRecord {
    val party = debtor.party
    val identity =
        PartnerIdentityChange(
            name = party.name,
            legalName = party.legalName,
            vatId = party.vatId,
            taxNumber = party.taxNumber,
            street = party.street,
            zip = party.zip,
            city = party.city,
            country = party.country,
            email = party.email,
            phone = party.phone,
        )
    val role =
        DebtorRoleChange(
            debtorNo = debtor.debtorNo,
            paymentTermsDays = debtor.paymentTermsDays,
            defaultRevenueAccountNo = debtor.defaultRevenueAccountNo,
            defaultBuCode = debtor.defaultBuCode,
            notes = debtor.notes,
            isActive = debtor.isActive,
            einvoiceFormat = debtor.einvoiceFormat,
        )
    update(debtor.id, identity, change(role))
    return checkNotNull(findById(debtor.id))
}

/** Deactivates [debtor] (every other column kept) and returns the stored row. */
fun DebtorRepository.deactivate(debtor: DebtorRecord): DebtorRecord = updateRoleOf(debtor) { it.copy(isActive = false) }
