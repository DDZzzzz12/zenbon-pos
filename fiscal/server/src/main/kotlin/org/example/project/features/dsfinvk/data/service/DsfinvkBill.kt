package org.example.project.features.dsfinvk.data.service

import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.payment.domain.models.PaymentRecord
import org.example.project.features.payment.domain.models.PaymentTypeRecord

/**
 * One bill as the DSFinV-K Bonkopf and tender producers read it: the [bill], the payments its Beleg is settled by
 * ([tenders], in id order) and the payment type of each of them ([tenderTypes], by type id, with its live flags).
 *
 * A sale's tenders are its own payments. A Storno Beleg carries no payment rows of its own: its tenders are the
 * original's payments it refunded (`refunded_bill_id`), which the producers negate.
 */
data class DsfinvkBill(
    val bill: BillRecord,
    val tenders: List<PaymentRecord>,
    val tenderTypes: Map<Long, PaymentTypeRecord>,
) {
    /** Whether the Beleg is a Storno (it names the bill it reverses). */
    val isStorno: Boolean get() = bill.deletedBillId != null

    companion object {
        /** The period's bills, in the period's order (id order). */
        fun of(period: DsfinvkPeriod): List<DsfinvkBill> =
            period.bills.map { bill -> of(bill, period.paymentsByBill, period.refundsByBill, period.paymentTypes) }

        /**
         * [bill] with its tenders from [paymentsByBill] (a sale) or [refundsByBill] (a Storno), and their types from
         * [paymentTypes]. Every payment names a type, so a missing type is a row written after the types were read:
         * refuse with the rows named rather than map the tender without its flags.
         */
        fun of(
            bill: BillRecord,
            paymentsByBill: Map<Long, List<PaymentRecord>>,
            refundsByBill: Map<Long, List<PaymentRecord>>,
            paymentTypes: Map<Long, PaymentTypeRecord>,
        ): DsfinvkBill {
            val tenders = (if (bill.deletedBillId != null) refundsByBill else paymentsByBill)[bill.id].orEmpty()
            val types =
                tenders.distinctBy { it.paymentTypeId }.associate { payment ->
                    payment.paymentTypeId to
                        (
                            paymentTypes[payment.paymentTypeId]
                                ?: error(
                                    "DSFinV-K export: payment type ${payment.paymentTypeId} of payment ${payment.id} " +
                                        "(bill ${payment.billId}, tender of bill ${bill.id}) not loaded with the period",
                                )
                        )
                }
            return DsfinvkBill(bill, tenders, types)
        }
    }
}
