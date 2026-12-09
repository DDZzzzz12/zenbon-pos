package org.example.project.features.customer.domain.repository

import org.example.project.features.customer.domain.models.CustomerAddressRecord
import org.example.project.features.customer.domain.models.NewCustomerAddress
import java.util.UUID

/**
 * Customer address data access over a [org.example.project.db.DatabaseEngine]. Returns
 * [CustomerAddressRecord]s; never opens a transaction (the calling service owns it).
 */
interface CustomerAddressRepository {
    /** Inserts an address with a fresh id and `created_at = updated_at = now`, and returns the stored row. */
    fun create(new: NewCustomerAddress): CustomerAddressRecord

    fun findById(id: UUID): CustomerAddressRecord?

    /** The addresses among [ids], in creation order; an unknown id is ignored, no ids runs no query. */
    fun findByIds(ids: Collection<UUID>): List<CustomerAddressRecord>

    /** A customer's addresses in creation order; [addressType] null means every type. */
    fun listByCustomer(
        customerId: UUID,
        addressType: String?,
    ): List<CustomerAddressRecord>

    /** A page of all addresses in creation order. */
    fun listAll(
        limit: Int,
        offset: Int,
    ): List<CustomerAddressRecord>

    /** Clears the default flag of every address of [customerId]; returns how many were default. */
    fun clearDefaults(customerId: UUID): Int
}
