package org.example.project.features.payment.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.payment.domain.models.PaymentTypeRecord

/**
 * Data access for payment types. Returns [PaymentTypeRecord]s; never opens a transaction (the calling
 * service owns it) and lets storage exceptions propagate.
 */
interface PaymentTypeRepository {
    /** All payment types ordered by name; inactive ones only when [includeInactive]. */
    fun getAllPaymentTypes(includeInactive: Boolean = false): List<PaymentTypeRecord>

    /** The payment type with this [id], or null. */
    fun getPaymentTypeById(id: Long): PaymentTypeRecord?

    /** The payment type named exactly [name], active or not, or null. */
    fun findByName(name: String): PaymentTypeRecord?

    /** Creates a payment type and returns it as stored; [isVoucher] marks the voucher tender. A duplicate name is a unique violation. */
    fun createPaymentType(
        name: String,
        en: String? = null,
        ch: String? = null,
        isCash: Boolean = false,
        isActive: Boolean,
        createsReceivable: Boolean = false,
        isVoucher: Boolean = false,
    ): PaymentTypeRecord

    /** Updates the given fields (null keeps the stored value) and stamps `updated_at`; null for an unknown id. */
    fun updatePaymentType(
        id: Long,
        name: String? = null,
        en: String? = null,
        ch: String? = null,
        isCash: Boolean? = null,
        isActive: Boolean? = null,
        createsReceivable: Boolean? = null,
        isVoucher: Boolean? = null,
    ): PaymentTypeRecord?

    /** Soft delete: deactivates the type and leaves `updated_at`. False for an unknown id. */
    fun deletePaymentType(id: Long): Boolean

    /** Whether a payment type has this [name], ignoring the row [excludeId]. */
    fun existsByName(
        name: String,
        excludeId: Long? = null,
    ): Boolean

    /** The active payment types ordered by name. */
    fun getActivePaymentTypes(): List<PaymentTypeRecord>

    /** The number of payment types; only active ones when [activeOnly]. */
    fun countPaymentTypes(activeOnly: Boolean = false): Long

    /** Active payment types stamped strictly after [since] (microsecond precision), ordered `updated_at, id`. */
    fun getPaymentTypesUpdatedAfter(since: LocalDateTime): List<PaymentTypeRecord>

    /** Removes every payment type (system reset). */
    fun deleteAll()
}
