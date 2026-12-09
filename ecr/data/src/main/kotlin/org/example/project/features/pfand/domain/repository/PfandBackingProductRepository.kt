package org.example.project.features.pfand.domain.repository

import org.example.project.features.pfand.domain.models.PfandTypeRecord

/**
 * The two system-managed products (deposit charge and deposit return) that every Pfand type owns.
 * Runs inside the calling service's transaction; a type's backing product is its lowest-id row of each kind.
 */
interface PfandBackingProductRepository {
    /** Creates the `PFAND-<id>` and `LEERGUT-<id>` products priced at the type's deposit value. */
    fun seed(type: PfandTypeRecord)

    /** Reprices and renames both products from [type], propagates its active state and stamps `updated_at`. */
    fun sync(type: PfandTypeRecord)

    /** Marks both products inactive. */
    fun deactivate(pfandTypeId: Long)
}
