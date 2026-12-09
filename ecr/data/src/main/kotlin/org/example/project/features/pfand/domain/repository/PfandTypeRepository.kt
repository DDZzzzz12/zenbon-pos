package org.example.project.features.pfand.domain.repository

import org.example.project.features.pfand.domain.models.PfandTypeChange
import org.example.project.features.pfand.domain.models.PfandTypeRecord
import org.example.project.money.Decimal

/**
 * Data access for the Pfand (deposit) type catalog.
 *
 * Never opens a transaction: every method runs inside the calling service's `Transactor.run` (writes
 * with `write = true`).
 */
interface PfandTypeRepository {
    /** Every type ordered by id; inactive ones only when [includeInactive]. */
    fun list(includeInactive: Boolean): List<PfandTypeRecord>

    fun findById(id: Long): PfandTypeRecord?

    /** The active type named [name]; with several active namesakes, the lowest id. */
    fun findActiveByName(name: String): PfandTypeRecord?

    /** Creates an active type; `created_at` and `updated_at` are the same stamp. */
    fun create(
        name: String,
        depositValue: Decimal,
        vatClass: String,
    ): PfandTypeRecord

    /** Writes every field of [change] and stamps `updated_at`; null when [id] is unknown. */
    fun update(
        id: Long,
        change: PfandTypeChange,
    ): PfandTypeRecord?

    /** Marks the type inactive and stamps `updated_at`; false when [id] is unknown. */
    fun deactivate(id: Long): Boolean
}
