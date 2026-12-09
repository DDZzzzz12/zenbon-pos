package org.example.project.features.kassenbuch.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryFilter
import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryView
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.KassenbuchEntryViewLoader
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.infrastructure.errors.PosException

/**
 * The database half of the three DATEV Kassenbuch exports (XML ledger, Buchungsstapel, Buchungsstapel mit Belegen).
 *
 * Every method **runs inside the caller's transaction** (`Transactor.run`) and opens none. It returns immutable
 * records, so the exporters read the linked PDFs, regenerate Z-Bon PDFs and build their files after the
 * transaction has ended.
 *
 * The period is the entries' `created_at` (the TSE-attested time, never the typed `beleg_datum`): the days
 * [startDate]..[endDate] are the range [startDate 00:00, endDate + 1 day 00:00). `beleg_datum` is operator-typed
 * and can name any date, so filtering on it would let a backdated entry fall into a period whose Kassenabschluss
 * is already closed and exported; the period an entry belongs to must be the attested one. Entries come newest `created_at`
 * first, then id descending, exactly the order the exporters have always written them in.
 */
class KassenbuchExportSource(
    private val entries: KassenbuchRecordRepository,
    private val views: KassenbuchEntryViewLoader,
    private val shops: ShopInfoRepository,
    private val documents: DocumentRecordRepository,
    private val invoices: InvoiceRecordRepository,
) {
    /**
     * The default shop's name and the export entries of the period, in book [cashBookIds] (null = all the shop's
     * books, an empty list = none). Refuses a missing shop 1 (404 "Default shop not found") and an empty period
     * (404 [emptyMessage]; each export words it its own way).
     */
    fun snapshot(
        startDate: String,
        endDate: String,
        cashBookIds: List<Long>?,
        emptyMessage: String,
    ): KassenbuchExportSnapshot {
        val shop = defaultShop()
        val periodViews = viewsOfShop(shop.shopId, startDate, endDate, cashBookIds)
        if (periodViews.isEmpty()) {
            throw PosException(PosErrorCode.RESOURCE_NOT_FOUND, HttpStatusCode.NotFound, emptyMessage)
        }
        return KassenbuchExportSnapshot(shopName = shop.shopName, entries = entriesOf(periodViews))
    }

    /** The default shop's entries of the period, as [snapshot] selects them; empty when there are none. 404 without shop 1. */
    fun views(
        startDate: String,
        endDate: String,
        cashBookIds: List<Long>?,
    ): List<KassenbuchEntryView> = viewsOfShop(defaultShop().shopId, startDate, endDate, cashBookIds)

    /** Shop [shopId]'s entries created on the days [startDate]..[endDate] (`YYYY-MM-DD`, both included), in book [cashBookIds]. */
    fun viewsOfShop(
        shopId: Long,
        startDate: String,
        endDate: String,
        cashBookIds: List<Long>?,
    ): List<KassenbuchEntryView> {
        val filter =
            KassenbuchEntryFilter(
                shopId = shopId,
                cashBookIds = cashBookIds,
                fromInclusive = LocalDate.parse(startDate).atTime(0, 0),
                toExclusive = LocalDate.parse(endDate).plus(1, DateTimeUnit.DAY).atTime(0, 0),
                unlinkedOnly = false,
            )
        return views.load(entries.entriesCreatedBetween(filter))
    }

    /**
     * The export entry of each of [entryViews], in the order given: its linked document, and for a linked `INVOICE`
     * document the supplier's invoice number. One batched read each for the documents, the normalized invoices and
     * the legacy rows, whatever the number of entries.
     */
    fun entriesOf(entryViews: List<KassenbuchEntryView>): List<KassenbuchExportEntry> {
        val linked = documents.findByIds(entryViews.mapNotNull { it.header.linkedDocumentId }.distinct())
        val invoiceDocumentIds = linked.values.filter { it.isInvoice() }.map { it.id }
        val supplierNumbers = supplierInvoiceNumbers(invoiceDocumentIds)
        return entryViews.map { view ->
            val document = view.header.linkedDocumentId?.let { linked[it] }
            KassenbuchExportEntry(
                view = view,
                linkedDocument = document,
                supplierInvoiceNumber = document?.let { supplierNumbers[it.id] },
            )
        }
    }

    /**
     * The supplier's invoice number of each of [documentIds] that has one: the normalized invoice's number first,
     * the frozen legacy row's second. Since Stage 4 nothing writes the legacy table, so reading it alone would emit
     * our own Beleg number for every newly linked invoice.
     */
    private fun supplierInvoiceNumbers(documentIds: List<Long>): Map<Long, String> {
        if (documentIds.isEmpty()) return emptyMap()
        val normalized = invoices.firstBySourceDocuments(documentIds)
        val legacy = documents.legacyInvoiceMetadataFor(documentIds)
        return documentIds
            .mapNotNull { id ->
                val number = normalized[id]?.header?.invoiceNumber ?: legacy[id]?.invoiceNumber
                number?.let { id to it }
            }.toMap()
    }

    private fun defaultShop(): ShopInfoRecord =
        shops.findById(1L)
            ?: throw PosException(PosErrorCode.RESOURCE_NOT_FOUND, HttpStatusCode.NotFound, "Default shop not found")
}
