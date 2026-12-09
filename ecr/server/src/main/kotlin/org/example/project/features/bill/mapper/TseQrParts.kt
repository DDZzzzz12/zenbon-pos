package org.example.project.features.bill.mapper

import org.example.project.core.domain.dto.tse.TseReceiptDataDto

/**
 * The TSE parts of a bill response ([BillTseParts.of]): the bill's own QR content and receipt data (null while it
 * has no TSE transaction) and the first order's StartTransaction time in epoch seconds (Tz. 2.7.2; null without orders).
 */
data class TseQrParts(
    val qrContent: String?,
    val receiptData: TseReceiptDataDto?,
    val firstOrderTseStart: Long?,
)
