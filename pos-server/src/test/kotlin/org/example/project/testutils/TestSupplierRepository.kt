package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.partner.data.repository.BusinessPartnerRepositoryImpl
import org.example.project.features.partner.domain.models.NewBusinessPartner
import org.example.project.features.supplier.data.repository.SupplierRepositoryImpl
import org.example.project.features.supplier.domain.models.NewSupplier
import org.example.project.features.supplier.domain.models.SupplierRecord
import org.example.project.features.supplier.domain.models.SupplierRoleChange
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.utils.formatter.currentTimeStamp

/** The production [BusinessPartnerRepositoryImpl] over the engine, for tests that run inside `transaction {}`. */
fun testBusinessPartnerRepository() = BusinessPartnerRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp)

/** The production [SupplierRepositoryImpl] over the engine, for tests that run inside `transaction {}`. */
fun testSupplierRepository() = SupplierRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp, testBusinessPartnerRepository())

/** Creates a supplier with its party under the first shop, as the tests' former `create(name, vatId, …)` did. */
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
