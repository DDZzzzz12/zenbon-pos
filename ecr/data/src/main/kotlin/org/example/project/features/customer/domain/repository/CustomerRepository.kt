package org.example.project.features.customer.domain.repository

import org.example.project.features.customer.domain.models.CustomerRecord
import org.example.project.features.customer.domain.models.NewCustomer
import java.util.UUID

/**
 * Customer data access over a [org.example.project.db.DatabaseEngine]. Returns [CustomerRecord]s; never
 * opens a transaction (the calling service owns it) and never validates or checks duplicates (the service
 * does, and the unique indexes remain the last guard).
 */
interface CustomerRepository {
    /** Inserts an active customer with a fresh id and `created_at = updated_at = now`, and returns the stored row. */
    fun create(new: NewCustomer): CustomerRecord

    fun findById(id: UUID): CustomerRecord?

    fun findByPhone(phone: String): CustomerRecord?

    /** The customers among [ids], in creation order; an unknown id is ignored. */
    fun findByIds(ids: Collection<UUID>): List<CustomerRecord>

    /**
     * A page in creation order. [active] null means every status. [search] matches first name, last name and
     * email case-insensitively and phone and customer number as a plain substring.
     */
    fun list(
        limit: Int,
        offset: Int,
        active: Boolean?,
        search: String?,
    ): List<CustomerRecord>

    fun existsByCustomerNumber(customerNumber: String): Boolean

    fun existsByEmail(email: String): Boolean

    fun existsByPhone(phone: String): Boolean
}
