package org.example.project.features.payment.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.Payment_type
import org.example.project.features.payment.domain.models.PaymentTypeRecord
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.utils.formatter.currentTimeStamp
import org.slf4j.LoggerFactory

/**
 * [PaymentTypeRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set of queries (`PaymentType.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `updated_at`; the column adapter truncates it to the microsecond the column keeps.
 */
class PaymentTypeRepositoryImpl(
    engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : PaymentTypeRepository {
    private val logger = LoggerFactory.getLogger(PaymentTypeRepositoryImpl::class.java)
    private val queries = EcrDatabases.create(engine.driver).paymentTypeQueries

    override fun getAllPaymentTypes(includeInactive: Boolean): List<PaymentTypeRecord> {
        val rows = if (includeInactive) queries.selectAll() else queries.selectActive()
        return rows.executeAsList().map { it.toRecord() }
    }

    override fun getPaymentTypeById(id: Long): PaymentTypeRecord? = queries.selectById(id).executeAsOneOrNull()?.toRecord()

    override fun findByName(name: String): PaymentTypeRecord? = queries.selectByName(name).executeAsOneOrNull()?.toRecord()

    override fun createPaymentType(
        name: String,
        en: String?,
        ch: String?,
        isCash: Boolean,
        isActive: Boolean,
        createsReceivable: Boolean,
        isVoucher: Boolean,
    ): PaymentTypeRecord {
        queries.insert(
            name = name,
            en_name = en,
            ch_name = ch,
            is_cash = isCash,
            is_voucher = isVoucher,
            creates_receivable = createsReceivable,
            is_active = isActive,
            updated_at = now(),
        )
        val id = queries.selectIdByName(name).executeAsOne()
        logger.info("Payment type created: {} (ID: {})", name, id)
        return reread(id)
    }

    override fun updatePaymentType(
        id: Long,
        name: String?,
        en: String?,
        ch: String?,
        isCash: Boolean?,
        isActive: Boolean?,
        createsReceivable: Boolean?,
        isVoucher: Boolean?,
    ): PaymentTypeRecord? {
        if (getPaymentTypeById(id) == null) {
            logger.warn("Payment type not found for update: {}", id)
            return null
        }
        queries.update(
            name = name,
            enName = en,
            chName = ch,
            isCash = isCash,
            isVoucher = isVoucher,
            isActive = isActive,
            createsReceivable = createsReceivable,
            updatedAt = now(),
            id = id,
        )
        logger.info("Payment type updated: ID {}", id)
        return reread(id)
    }

    override fun deletePaymentType(id: Long): Boolean {
        if (getPaymentTypeById(id) == null) return false
        queries.deactivate(id)
        logger.info("Payment type deactivated: ID {}", id)
        return true
    }

    override fun existsByName(
        name: String,
        excludeId: Long?,
    ): Boolean {
        val count =
            if (excludeId != null) {
                queries.countByNameExcludingId(name = name, excludedId = excludeId).executeAsOne()
            } else {
                queries.countByName(name).executeAsOne()
            }
        return count > 0
    }

    override fun getActivePaymentTypes(): List<PaymentTypeRecord> = getAllPaymentTypes(includeInactive = false)

    override fun countPaymentTypes(activeOnly: Boolean): Long = if (activeOnly) queries.countActive().executeAsOne() else queries.countAll().executeAsOne()

    override fun getPaymentTypesUpdatedAfter(since: LocalDateTime): List<PaymentTypeRecord> =
        queries.selectUpdatedAfter(since = since).executeAsList().map { it.toRecord() }

    override fun deleteAll() {
        queries.deleteAll()
    }

    private fun reread(id: Long): PaymentTypeRecord = checkNotNull(getPaymentTypeById(id)) { "Payment type $id vanished after its write" }

    private fun Payment_type.toRecord() =
        PaymentTypeRecord(
            id = id,
            name = name,
            enName = en_name,
            chName = ch_name,
            isCash = is_cash,
            isVoucher = is_voucher,
            createsReceivable = creates_receivable,
            isActive = is_active,
            updatedAt = updated_at,
        )
}
