package org.example.project.features.kassenbuch

import kotlinx.datetime.LocalDateTime
import org.example.project.features.payment.domain.models.PaymentTypeRecord
import org.example.project.features.payment.domain.repository.PaymentTypeRepository

/**
 * A [PaymentTypeRepository] that knows the payment types [ids] (active and inactive alike) and nothing else: the only
 * read the Kassenbuch row writer makes. [reads] counts the calls of [getAllPaymentTypes]; every other member fails.
 */
class KnownPaymentTypes(
    private val ids: Set<Long>,
) : PaymentTypeRepository {
    var reads = 0
        private set

    override fun getAllPaymentTypes(includeInactive: Boolean): List<PaymentTypeRecord> {
        check(includeInactive) { "the writer must see inactive payment types too" }
        reads += 1
        return ids.map { id ->
            PaymentTypeRecord(
                id = id,
                name = "Typ $id",
                enName = null,
                chName = null,
                isCash = false,
                isVoucher = false,
                createsReceivable = false,
                isActive = id % 2 == 0L,
                updatedAt = LocalDateTime(2026, 1, 1, 0, 0),
            )
        }
    }

    override fun getPaymentTypeById(id: Long): PaymentTypeRecord? = notUsed()

    override fun findByName(name: String): PaymentTypeRecord? = notUsed()

    override fun createPaymentType(
        name: String,
        en: String?,
        ch: String?,
        isCash: Boolean,
        isActive: Boolean,
        createsReceivable: Boolean,
        isVoucher: Boolean,
    ): PaymentTypeRecord = notUsed()

    override fun updatePaymentType(
        id: Long,
        name: String?,
        en: String?,
        ch: String?,
        isCash: Boolean?,
        isActive: Boolean?,
        createsReceivable: Boolean?,
        isVoucher: Boolean?,
    ): PaymentTypeRecord? = notUsed()

    override fun deletePaymentType(id: Long): Boolean = notUsed()

    override fun existsByName(
        name: String,
        excludeId: Long?,
    ): Boolean = notUsed()

    override fun getActivePaymentTypes(): List<PaymentTypeRecord> = notUsed()

    override fun countPaymentTypes(activeOnly: Boolean): Long = notUsed()

    override fun getPaymentTypesUpdatedAfter(since: LocalDateTime): List<PaymentTypeRecord> = notUsed()

    override fun deleteAll() = notUsed()

    private fun notUsed(): Nothing = throw NotImplementedError("the Kassenbuch row writer reads getAllPaymentTypes(includeInactive = true) only")
}
