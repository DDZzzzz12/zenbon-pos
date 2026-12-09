@file:OptIn(kotlin.time.ExperimentalTime::class)

package org.example.project.features.bill.mapper

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toInstant
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.repository.TseTransactionReader
import org.example.project.utils.builder.tse.toTseQrCodeContent
import org.example.project.utils.builder.tse.toTseReceiptData
import org.example.project.utils.formatter.getTimeZone

/**
 * The TSE parts of a bill response ([TseQrParts]), read as records through fiscal's [TseTransactionReader] on the
 * caller's transaction. One read per bill and one per first order, as the entity mapper's lazy references did.
 */
object BillTseParts {
    /** The QR content and receipt data of [view]'s own TSE transaction, and its first order's start time. */
    fun of(
        view: BillView,
        tse: TseTransactionReader,
    ): TseQrParts {
        val own = view.tseTransactionId?.let(tse::findById)
        val firstOrderTse = view.firstOrderTseTransactionId?.let(tse::findById)
        return TseQrParts(
            qrContent = own?.toTseQrCodeContent(),
            receiptData = own?.toTseReceiptData(),
            firstOrderTseStart = view.firstOrderTime?.let { firstOrderStart(it, firstOrderTse) },
        )
    }

    /**
     * The Tz.-2.7.2 start time of a first order placed at [orderTime] and signed as [tse], in epoch seconds: the
     * persisted StartTransaction log time, else the finish log time, else the server-clock start time, and finally
     * the order's own capture time. The server-clock times are decoded in the zone they were WRITTEN in — the shop
     * zone (currentTimeStamp() → TimezoneConfig, getApplicationTimeZone()), not UTC and not the JVM default (round-3
     * STAM-2/TSER-10).
     */
    fun firstOrderStart(
        orderTime: LocalDateTime,
        tse: TseTransactionRecord?,
    ): Long =
        tse?.tseStartTimestamp
            ?: tse?.tseTimestamp
            ?: tse?.startTime?.toInstant(getTimeZone())?.epochSeconds
            ?: orderTime.toInstant(getTimeZone()).epochSeconds
}
