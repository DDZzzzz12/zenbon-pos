package org.example.project.features.document.data.service

import org.example.project.features.document.domain.mapper.InvoiceAggregate
import org.example.project.features.document.domain.mapper.InvoiceStornoPair
import org.example.project.features.document.domain.models.InvoiceBookingRecord
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.repository.InvoiceRecordRepository

/**
 * Loads the [InvoiceAggregate] of every invoice in a batch with a **fixed number of queries**, whatever the
 * batch's size: the four child reads, one Storno candidate read ([InvoiceStornoResolver.pairsFor]) and, for
 * corrections outside the batch, one record read and one booking read (the Storno's time is the
 * correction's `created_at`, its reason the correction's booking text). A read with nothing to ask for is
 * skipped, so the number is an upper bound.
 *
 * It never opens a transaction: call it inside the caller's, and map the aggregates there.
 */
class InvoiceAggregateLoader(
    private val invoices: InvoiceRecordRepository,
    private val storno: InvoiceStornoResolver,
) {
    /** The aggregate of each invoice in [batch], keyed by invoice id, in [batch]'s order. */
    fun load(batch: Collection<InvoiceRecord>): Map<Long, InvoiceAggregate> {
        if (batch.isEmpty()) return emptyMap()
        val ids = batch.map { it.id }
        val lines = invoices.linesFor(ids)
        val vatBreakdown = invoices.vatBreakdownFor(ids)
        val allowancesCharges = invoices.allowancesChargesFor(ids)
        val bookings = invoices.bookingsFor(ids)
        val stornos = stornoPairs(batch, bookings)

        return batch.associate { invoice ->
            invoice.id to
                InvoiceAggregate(
                    invoice = invoice,
                    lines = lines[invoice.id].orEmpty(),
                    vatBreakdown = vatBreakdown[invoice.id].orEmpty(),
                    allowancesCharges = allowancesCharges[invoice.id].orEmpty(),
                    booking = bookings[invoice.id],
                    storno = stornos[invoice.id],
                )
        }
    }

    /** The Storno of each invoice in [batch] that is half of one; corrections outside the batch are read in one batch. */
    private fun stornoPairs(
        batch: Collection<InvoiceRecord>,
        bookings: Map<Long, InvoiceBookingRecord>,
    ): Map<Long, InvoiceStornoPair> {
        val pairs = storno.pairsFor(batch)
        if (pairs.isEmpty()) return emptyMap()
        val inBatch = batch.associateBy { it.id }
        val outside =
            pairs.values
                .map { it.correctionId }
                .filterNot { it in inBatch }
                .toSet()
        val corrections = inBatch + invoices.findByIds(outside)
        val correctionBookings = bookings + invoices.bookingsFor(outside)

        return pairs.mapValues { (_, pair) ->
            InvoiceStornoPair(
                originalId = pair.originalId,
                correctionId = pair.correctionId,
                reason = correctionBookings[pair.correctionId]?.bookingText,
                cancelledAt = corrections.getValue(pair.correctionId).createdAt,
            )
        }
    }
}
