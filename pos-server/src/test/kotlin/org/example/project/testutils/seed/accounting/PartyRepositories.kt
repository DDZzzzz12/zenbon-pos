package org.example.project.testutils.seed.accounting

import org.example.project.core.domain.enums.salesinvoice.EInvoiceFormatPreference
import org.example.project.features.debtor.domain.models.DebtorRecord
import org.example.project.features.debtor.domain.models.DebtorRoleChange
import org.example.project.features.debtor.domain.models.NewDebtor
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.partner.domain.models.NewBusinessPartner
import org.example.project.features.partner.domain.models.PartnerIdentityChange
import org.example.project.features.supplier.domain.models.NewSupplier
import org.example.project.features.supplier.domain.models.SupplierRecord
import org.example.project.features.supplier.domain.models.SupplierRoleChange
import org.example.project.features.supplier.domain.repository.SupplierRepository

// Engine-neutral party fixtures on the production repositories (step 5 S4i), called inside a transaction
// (`AccountingScopeTest.tx`, `TestSeed.write`). Copies of the helpers in `testutils/TestDebtorRepository.kt` and
// `testutils/TestSupplierRepository.kt`, which sit beside the bridge factories that S7 deletes; `createDebtor` takes the
// shop explicitly, because the old default read the first shop through the bridge (H2).

/** A debtor with a new party under [shopId]; values raw, the repository canonicalises them. */
@Suppress("LongParameterList")
fun DebtorRepository.createDebtor(
    shopId: Long,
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

/** A supplier with its party under the first shop, as `testutils.createSupplier` made it. */
@Suppress("LongParameterList")
fun SupplierRepository.createSupplier(
    name: String,
    vatId: String? = null,
    taxNumber: String? = null,
    street: String? = null,
    zip: String? = null,
    city: String? = null,
    country: String? = null,
    email: String? = null,
    phone: String? = null,
    isProvisional: Boolean = false,
): SupplierRecord =
    create(
        NewSupplier(
            party =
                NewBusinessPartner(
                    shopId = checkNotNull(firstShopId()) { "No shop configured" },
                    name = name,
                    vatId = vatId,
                    taxNumber = taxNumber,
                    street = street,
                    zip = zip,
                    city = city,
                    country = country,
                    email = email,
                    phone = phone,
                ),
            isProvisional = isProvisional,
        ),
    )

/** Sets the creditor number of [supplier] (every other role column kept) and returns the stored row. */
fun SupplierRepository.withCreditorNo(
    supplier: SupplierRecord,
    creditorNo: String?,
): SupplierRecord = updateRoleOf(supplier) { it.copy(creditorNo = creditorNo) }

/** Rewrites the role columns of [supplier] through [change] applied to its current values; returns the stored row. */
fun SupplierRepository.updateRoleOf(
    supplier: SupplierRecord,
    change: (SupplierRoleChange) -> SupplierRoleChange,
): SupplierRecord {
    val current =
        SupplierRoleChange(
            creditorNo = supplier.creditorNo,
            sepaCreditorId = supplier.sepaCreditorId,
            defaultAccountNo = supplier.defaultAccountNo,
            defaultBuCode = supplier.defaultBuCode,
            defaultCostCenter = supplier.defaultCostCenter,
            paymentTermsDays = supplier.paymentTermsDays,
            notes = supplier.notes,
            isActive = supplier.isActive,
            isProvisional = supplier.isProvisional,
        )
    updateRole(supplier.id, change(current))
    return checkNotNull(findById(supplier.id))
}
