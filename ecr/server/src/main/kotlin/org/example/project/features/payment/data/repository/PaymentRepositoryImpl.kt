package org.example.project.features.payment.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.bill.domain.models.NewPayment
import org.example.project.features.payment.domain.models.PaymentRecord
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.money.Decimal
import org.example.project.utils.readInChunks

/**
 * [PaymentRepository] on any [DatabaseEngine] through the shared queries (`Payment.sq`). Never opens a transaction;
 * the calling service owns it.
 */
class PaymentRepositoryImpl(
    private val engine: DatabaseEngine,
) : PaymentRepository {
    private val queries = EcrDatabases.create(engine.driver).paymentQueries

    override fun byBill(billId: Long): List<PaymentRecord> = queries.selectByBill(billId, ::record).executeAsList()

    override fun byBills(ids: Collection<Long>): Map<Long, List<PaymentRecord>> {
        if (ids.isEmpty()) return emptyMap()
        val rows = ids.readInChunks { chunk -> queries.selectByBills(chunk, ::record).executeAsList() }.groupBy { it.billId }
        return ids.associateWith { rows[it].orEmpty() }
    }

    override fun refundsOf(billIds: Collection<Long>): Map<Long, List<PaymentRecord>> {
        if (billIds.isEmpty()) return emptyMap()
        val rows = billIds.readInChunks { chunk -> queries.selectRefundsOf(chunk, ::record).executeAsList() }.groupBy { it.refundedBillId }
        return billIds.associateWith { rows[it].orEmpty() }
    }

    override fun billIdsOf(paymentIds: Collection<Long>): Map<Long, Long> {
        if (paymentIds.isEmpty()) return emptyMap()
        return paymentIds
            .readInChunks { chunk -> queries.selectBillIdsOf(chunk) { id, billId -> id to billId }.executeAsList() }
            .toMap()
    }

    override fun insert(p: NewPayment): Long {
        queries.insert(
            billId = p.billId,
            paymentTypeId = p.paymentTypeId,
            amount = p.amount,
            paymentStatus = p.status.name,
            paymentTime = p.paymentTime,
            currency = p.currency,
            createsReceivable = p.createsReceivable,
        )
        return engine.sql.lastInsertId()
    }

    override fun refund(
        ids: Collection<Long>,
        reverseBillId: Long,
        at: LocalDateTime,
    ): Int {
        if (ids.isEmpty()) return 0
        return queries.refund(reverseBillId = reverseBillId, refundTime = at, ids = ids.distinct()).value.toInt()
    }

    @Suppress("LongParameterList") // the column list of a payment row with its type's names and flags
    private fun record(
        id: Long,
        billId: Long,
        paymentTypeId: Long,
        paymentTypeName: String,
        paymentTypeEn: String?,
        paymentTypeCh: String?,
        isVoucher: Boolean,
        isCash: Boolean,
        amount: Decimal,
        paymentStatus: String,
        paymentTime: LocalDateTime,
        refundedBillId: Long?,
        refundTime: LocalDateTime?,
        currency: String,
        createsReceivable: Boolean,
        transactionId: String?,
    ) = PaymentRecord(
        id = id,
        billId = billId,
        paymentTypeId = paymentTypeId,
        paymentTypeName = paymentTypeName,
        paymentTypeEn = paymentTypeEn,
        paymentTypeCh = paymentTypeCh,
        isVoucher = isVoucher,
        isCash = isCash,
        amount = amount,
        paymentStatus = PaymentStatus.valueOf(paymentStatus),
        paymentTime = paymentTime,
        refundedBillId = refundedBillId,
        refundTime = refundTime,
        currency = currency,
        createsReceivable = createsReceivable,
        transactionId = transactionId,
    )
}
