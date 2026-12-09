package org.example.project.features.tse.data.service

import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.order.domain.repository.CancellationRepository
import org.example.project.features.order.domain.repository.OrderRepository
import org.slf4j.LoggerFactory

/**
 * Writes a queued Vorgang's signing status, and its signed TSE transaction once there is one, onto the Vorgang itself
 * (bill, order, cancellation batch or Kassenbuch entry), through the owning area's repository.
 *
 * Non-suspend; runs on the caller's transaction and never opens one. A database failure is never caught here: it
 * fails the caller's transaction, so the queue's bookkeeping and the Vorgang's status commit together or not at all.
 * The one failure that is translated is a reference that is not a numeric id: the signature could then never be linked
 * to its Vorgang, which must fail loudly rather than leave the Vorgang "ausstehend" while the queue reports success
 * (audit H9).
 */
class TseVorgangStatusWriter(
    private val bills: BillRepository,
    private val orders: OrderRepository,
    private val cancellations: CancellationRepository,
    private val kassenbuch: KassenbuchRecordRepository,
) {
    private val logger = LoggerFactory.getLogger(TseVorgangStatusWriter::class.java)

    /**
     * Stamps [status] on Vorgang ([referenceId], [entityType]) and links [tseTransactionId] when given; a null
     * [tseTransactionId] leaves the stored link as it is. A Vorgang that no longer exists is logged and left alone.
     *
     * @throws IllegalStateException when [referenceId] cannot name the Vorgang (not numeric, or for a cancellation
     *   neither a batch id nor the legacy `id;id;…` shape).
     */
    fun write(
        referenceId: String,
        entityType: TseEntityType,
        status: TseSigningStatus,
        tseTransactionId: Long? = null,
    ) {
        try {
            when (entityType) {
                TseEntityType.BILL -> warnIfMissing(bills.recordSigning(referenceId.toLong(), tseTransactionId, status), referenceId, entityType)
                TseEntityType.ORDER -> warnIfMissing(orders.recordSigning(referenceId.toLong(), tseTransactionId, status), referenceId, entityType)
                TseEntityType.KASSENBUCH ->
                    warnIfMissing(kassenbuch.recordSigning(referenceId.toLong(), tseTransactionId, status), referenceId, entityType)
                TseEntityType.CANCELLATION -> writeCancellation(referenceId, status, tseTransactionId)
                TseEntityType.VOUCHER -> logger.debug("Skipping signing status update for VOUCHER $referenceId")
            }
        } catch (e: NumberFormatException) {
            throw IllegalStateException(
                "referenceId '$referenceId' for $entityType is not a numeric entity id — signature cannot be linked",
                e,
            )
        }
    }

    /**
     * The cancellation rows one cancel action created, by the batch id its producer queued
     * (`OrderItemServiceImpl.cancelOrderItems` enqueues `referenceId = batchId`, a UUID, because the former
     * `items.joinToString(";")` overflowed `tse_signing_queue.reference_id` at ~12 items). A queue row written before
     * the producer switched still carries the legacy `id;id;…` of order item ids; when the batch id matches nothing,
     * that shape is read instead, so the arm never succeeds having linked nothing. A reference that is neither throws
     * [NumberFormatException].
     */
    private fun writeCancellation(
        referenceId: String,
        status: TseSigningStatus,
        tseTransactionId: Long?,
    ) {
        if (cancellations.recordSigning(referenceId, tseTransactionId, status) > 0) return
        val legacyItemIds = referenceId.split(";").map { it.trim().toLong() }
        cancellations.recordSigningOfLegacyItems(legacyItemIds, tseTransactionId, status)
    }

    private fun warnIfMissing(
        written: Boolean,
        referenceId: String,
        entityType: TseEntityType,
    ) {
        if (!written) logger.warn("No $entityType $referenceId to record the TSE signing status on")
    }
}
