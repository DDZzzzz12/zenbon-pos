package org.example.project.features.salesinvoice.data.service

import org.example.project.features.salesinvoice.domain.service.DraftTseBlock
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.repository.TseTransactionReader
import org.example.project.utils.builder.tse.toTseQrCodeContent

/**
 * Reads a bill's fiscal TSE transaction for the invoice snapshot, by the id the bill record carries: a
 * `tse_transaction` record through fiscal's [TseTransactionReader] port, on the caller's transaction. This is the one
 * place the sales-invoice paths read the fiscal TSE transaction.
 */
class BillTseSnapshotReader(
    private val tse: TseTransactionReader,
) {
    /** The structured signature block a from-bill draft freezes; null when the transaction does not exist. */
    fun draftBlock(tseTransactionId: Long): DraftTseBlock? = tse.findById(tseTransactionId)?.toDraftBlock()

    /**
     * The Anhang I payload of the transaction, only when its TANR is [expectedTanr] (and, inside
     * [toTseQrCodeContent], only for a NORMAL-mode signature).
     */
    fun qrPayload(
        tseTransactionId: Long,
        expectedTanr: Long?,
    ): String? {
        val tx = tse.findById(tseTransactionId) ?: return null
        if (expectedTanr == null || tx.transactionNumber != expectedTanr) return null
        return tx.toTseQrCodeContent()
    }

    private fun TseTransactionRecord.toDraftBlock() =
        DraftTseBlock(
            serialNumber = tseSerialNumber,
            transactionNumber = transactionNumber,
            signatureCounter = signatureCounter,
            signature = signature,
            signatureAlgorithm = signatureAlgorithm,
            logTimeFormat = logTimeFormat,
            processType = processType,
            startTime = startTime,
            endTime = endTime,
            timestamp = tseTimestamp,
            startTimestamp = tseStartTimestamp,
        )
}
