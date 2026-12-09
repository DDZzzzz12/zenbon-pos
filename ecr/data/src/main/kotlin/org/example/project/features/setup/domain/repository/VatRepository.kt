package org.example.project.features.setup.domain.repository

import org.example.project.features.payment.domain.models.VatRecord
import org.example.project.money.Decimal

/**
 * Data access for the `vat` table.
 *
 * Never opens a transaction: every method runs inside the calling service's `Transactor.run` (writes
 * with `write = true`). Database errors propagate unchanged; a duplicate id or class surfaces as the
 * engine's unique violation.
 */
interface VatRepository {
    /** Every VAT rate, ordered by class. */
    fun findAll(): List<VatRecord>

    fun findById(vatId: String): VatRecord?

    fun findByVatClass(vatClass: String): VatRecord?

    fun exists(vatId: String): Boolean

    fun vatClassExists(vatClass: String): Boolean

    /**
     * True when nothing references [vatId]: no order line (`t_order_item`), no bill VAT row (`bill_vat_detail`) and no
     * closing's VAT total (`tax_group`). The predicate both of a delete and of a rate change.
     */
    fun canDelete(vatId: String): Boolean

    fun count(): Long

    /** Inserts a VAT rate with the explicit [vatId]; [vatRate] is stored at scale 4 (HALF_UP). */
    fun create(
        vatId: String,
        vatClass: String,
        vatRate: Decimal,
    ): VatRecord

    /** Writes the non-null fields; null keeps the stored value. Returns null for an unknown [vatId]. */
    fun update(
        vatId: String,
        vatClass: String? = null,
        vatRate: Decimal? = null,
    ): VatRecord?

    /** Deletes [vatId]; false when no such row exists. */
    fun delete(vatId: String): Boolean

    /**
     * Inserts whichever of the standard German rates is missing by id — `A`/`STANDARD_19`/0.19,
     * `B`/`REDUCED_7`/0.07, `C`/`ZERO`/0 — and returns the three rows in that order. A row that exists
     * under one of these ids is kept as it is.
     */
    fun setStandardGermanRates(): List<VatRecord>

    fun deleteAll()
}
