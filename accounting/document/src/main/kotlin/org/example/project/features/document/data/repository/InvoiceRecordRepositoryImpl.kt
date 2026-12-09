package org.example.project.features.document.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.db.DatabaseEngine
import org.example.project.db.UniqueKey
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.document.domain.models.InvoiceAllowanceChargeRecord
import org.example.project.features.document.domain.models.InvoiceBookingChange
import org.example.project.features.document.domain.models.InvoiceBookingRecord
import org.example.project.features.document.domain.models.InvoiceHeader
import org.example.project.features.document.domain.models.InvoiceLineRecord
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.models.InvoiceStornoKey
import org.example.project.features.document.domain.models.InvoiceVatBreakdownRecord
import org.example.project.features.document.domain.models.UncapturedInvoiceDocument
import org.example.project.features.document.domain.repository.AllowanceChargeRow
import org.example.project.features.document.domain.repository.InvoiceLineRow
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.document.domain.repository.VatBreakdownRow
import org.example.project.money.Decimal
import java.math.BigDecimal

/**
 * The unique key behind one booking row per invoice: two concurrent first writes of one invoice's booking can
 * only make the second insert hit it (its transaction then fails; nothing is retried).
 */
val INVOICE_BOOKING_KEY = UniqueKey("invoice_booking", listOf("invoice_id"), "idx_invoice_booking_invoice_id")

/** The unique key that refuses two lines with one `line_id` on one invoice (a payload with duplicate line ids). */
val INVOICE_LINE_KEY = UniqueKey("invoice_line", listOf("invoice_id", "line_id"), "idx_invoice_line_invoice_id_line_id")

/**
 * [InvoiceRecordRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction and
 * catches nothing: a unique-key violation ([INVOICE_BOOKING_KEY], [INVOICE_LINE_KEY]) fails the caller's
 * transaction. `created_at` and `updated_at` are stamped from [clock]; inserts read the stored row back.
 *
 * Money crosses into the records as [BigDecimal] at the column scale (the adapters decode at it) and is
 * written as [Decimal], which the adapter rounds HALF_UP to the column scale (4 for amounts, 2 for rates and
 * percentages). `IN` lists are chunked at [IN_LIST_CHUNK] ids; an id's rows always land in one chunk, so the
 * per-invoice id order survives.
 */
class InvoiceRecordRepositoryImpl(
    private val engine: DatabaseEngine,
    private val clock: () -> LocalDateTime,
) : InvoiceRecordRepository {
    private val db = AccountingDatabases.create(engine.driver)
    private val invoices = db.invoiceQueries
    private val children = db.invoiceChildrenQueries
    private val lists = db.invoiceListsQueries

    /** The document is checked first so a missing one is today's `NoSuchElementException`, not a foreign-key failure. */
    override fun create(
        sourceDocumentId: Long?,
        header: InvoiceHeader,
    ): InvoiceRecord {
        if (sourceDocumentId != null && invoices.selectDocumentExists(sourceDocumentId).executeAsOneOrNull() == null) {
            throw NoSuchElementException("Document not found: $sourceDocumentId")
        }
        val b = toHeaderBindings(header)
        invoices.insertInvoice(
            sourceDocumentId = sourceDocumentId,
            eInvoiceFormat = b.eInvoiceFormat,
            extractionSource = b.extractionSource,
            invoiceNumber = b.invoiceNumber,
            issueDate = b.issueDate,
            dueDate = b.dueDate,
            deliveryDate = b.deliveryDate,
            currency = b.currency,
            invoiceTypeCode = b.invoiceTypeCode,
            precedingInvoiceReference = b.precedingInvoiceReference,
            buyerReference = b.buyerReference,
            sellerName = b.sellerName,
            sellerVatId = b.sellerVatId,
            sellerTaxNumber = b.sellerTaxNumber,
            sellerStreet = b.sellerStreet,
            sellerZip = b.sellerZip,
            sellerCity = b.sellerCity,
            sellerCountry = b.sellerCountry,
            sellerPhone = b.sellerPhone,
            sellerEmail = b.sellerEmail,
            paymentIban = b.paymentIban,
            paymentReference = b.paymentReference,
            paymentTermsText = b.paymentTermsText,
            lineNetTotal = b.lineNetTotal,
            taxExclusiveTotal = b.taxExclusiveTotal,
            taxTotal = b.taxTotal,
            taxInclusiveTotal = b.taxInclusiveTotal,
            amountDue = b.amountDue,
            createdAt = clock(),
        )
        return checkNotNull(findById(engine.sql.lastInsertId())) { "Inserted invoice not found" }
    }

    override fun updateHeader(
        id: Long,
        header: InvoiceHeader,
    ): Boolean {
        val b = toHeaderBindings(header)
        return invoices
            .updateInvoiceHeader(
                eInvoiceFormat = b.eInvoiceFormat,
                extractionSource = b.extractionSource,
                invoiceNumber = b.invoiceNumber,
                issueDate = b.issueDate,
                dueDate = b.dueDate,
                deliveryDate = b.deliveryDate,
                currency = b.currency,
                invoiceTypeCode = b.invoiceTypeCode,
                precedingInvoiceReference = b.precedingInvoiceReference,
                buyerReference = b.buyerReference,
                sellerName = b.sellerName,
                sellerVatId = b.sellerVatId,
                sellerTaxNumber = b.sellerTaxNumber,
                sellerStreet = b.sellerStreet,
                sellerZip = b.sellerZip,
                sellerCity = b.sellerCity,
                sellerCountry = b.sellerCountry,
                sellerPhone = b.sellerPhone,
                sellerEmail = b.sellerEmail,
                paymentIban = b.paymentIban,
                paymentReference = b.paymentReference,
                paymentTermsText = b.paymentTermsText,
                lineNetTotal = b.lineNetTotal,
                taxExclusiveTotal = b.taxExclusiveTotal,
                taxTotal = b.taxTotal,
                taxInclusiveTotal = b.taxInclusiveTotal,
                amountDue = b.amountDue,
                updatedAt = clock(),
                id = id,
            ).value > 0L
    }

    override fun replaceVatBreakdown(
        id: Long,
        rows: List<VatBreakdownRow>,
    ) {
        touchOrRefuse(id)
        children.deleteVatBreakdown(id)
        rows.forEach { row ->
            children.insertVatBreakdown(
                invoiceId = id,
                vatCategoryCode = row.vatCategoryCode,
                vatRate = toMoney(row.vatRate),
                taxableAmount = toMoney(row.taxableAmount),
                vatAmount = toMoney(row.vatAmount),
                exemptionReasonCode = row.exemptionReasonCode,
                exemptionReasonText = row.exemptionReasonText,
                description = row.description,
            )
        }
    }

    override fun replaceLines(
        id: Long,
        rows: List<InvoiceLineRow>,
    ) {
        touchOrRefuse(id)
        children.deleteLines(id)
        rows.forEach { row ->
            children.insertLine(
                invoiceId = id,
                lineId = row.lineId,
                itemName = row.itemName,
                itemDescription = row.itemDescription,
                quantity = toMoney(row.quantity),
                unitCode = row.unitCode,
                netUnitPrice = toMoney(row.netUnitPrice),
                lineNetAmount = toMoney(row.lineNetAmount),
                vatCategoryCode = row.vatCategoryCode,
                vatRate = toMoney(row.vatRate),
                sellerItemId = row.sellerItemId,
                buyerItemId = row.buyerItemId,
                itemStandardId = row.itemStandardId,
            )
        }
    }

    override fun replaceAllowancesCharges(
        id: Long,
        rows: List<AllowanceChargeRow>,
    ) {
        touchOrRefuse(id)
        children.deleteAllowancesCharges(id)
        rows.forEach { row ->
            children.insertAllowanceCharge(
                invoiceId = id,
                isCharge = row.isCharge,
                amount = toMoney(row.amount),
                baseAmount = row.baseAmount?.let(::toMoney),
                percentage = row.percentage?.let(::toMoney),
                reasonCode = row.reasonCode,
                reasonText = row.reasonText,
                vatCategoryCode = row.vatCategoryCode,
                vatRate = toMoney(row.vatRate),
            )
        }
    }

    /**
     * Reads the stored row, merges with [InvoiceBookingChange.applyTo] and writes all ten columns (update when a
     * row exists, insert otherwise). Writing all ten is safe because the merge started from the stored row.
     */
    override fun upsertBooking(
        id: Long,
        change: InvoiceBookingChange,
    ): InvoiceBookingRecord {
        if (invoices.selectInvoiceById(id).executeAsOneOrNull() == null) throw NoSuchElementException("Invoice not found: $id")
        val current = children.selectBookingByInvoice(id, ::toBookingRecord).executeAsOneOrNull()
        val values = change.applyTo(current)
        if (current != null) {
            children.updateBooking(
                accountNo = values.accountNo,
                bpAccountNo = values.bpAccountNo,
                buCode = values.buCode,
                bookingText = values.bookingText,
                costCategoryId = values.costCategoryId,
                costCategoryId2 = values.costCategoryId2,
                costAmount = values.costAmount?.let(::toMoney),
                typeOfReceivable = values.typeOfReceivable,
                paymentDunningBlock = values.paymentDunningBlock,
                paidAt = values.paidAt,
                invoiceId = id,
            )
        } else {
            children.insertBooking(
                invoiceId = id,
                accountNo = values.accountNo,
                bpAccountNo = values.bpAccountNo,
                buCode = values.buCode,
                bookingText = values.bookingText,
                costCategoryId = values.costCategoryId,
                costCategoryId2 = values.costCategoryId2,
                costAmount = values.costAmount?.let(::toMoney),
                typeOfReceivable = values.typeOfReceivable,
                paymentDunningBlock = values.paymentDunningBlock,
                paidAt = values.paidAt,
            )
        }
        return checkNotNull(children.selectBookingByInvoice(id, ::toBookingRecord).executeAsOneOrNull()) { "Written booking not found" }
    }

    override fun linkSupplierIfUnlinked(
        id: Long,
        supplierId: Long,
    ): Boolean = invoices.linkSupplierIfUnlinked(supplierId = supplierId, id = id).value > 0L

    override fun markReviewed(
        id: Long,
        at: LocalDateTime,
    ): Boolean = invoices.markReviewed(reviewedAt = at, id = id).value > 0L

    /**
     * SQLDelight types the `COALESCE` argument as text rather than through the column adapter, so [reviewedAt] is
     * encoded here exactly as the adapter would encode it.
     */
    override fun settleStornoHalf(
        id: Long,
        reviewedAt: LocalDateTime,
    ) {
        val settled =
            invoices
                .settleStornoHalf(
                    zero = Decimal.ZERO,
                    reviewedAt = LocalDateTimeTextAdapter.encode(reviewedAt),
                    updatedAt = clock(),
                    id = id,
                ).value
        if (settled == 0L) throw NoSuchElementException("Invoice not found: $id")
    }

    override fun setOpenAmount(
        id: Long,
        openAmount: BigDecimal?,
    ) {
        invoices.setOpenAmount(openAmount = openAmount?.let(::toMoney), id = id)
    }

    override fun findById(id: Long): InvoiceRecord? = invoices.selectInvoiceById(id, ::toInvoiceRecord).executeAsOneOrNull()

    override fun findByIds(ids: Collection<Long>): Map<Long, InvoiceRecord> =
        chunked(ids)
            .flatMap { chunk -> invoices.selectInvoicesByIds(chunk, ::toInvoiceRecord).executeAsList() }
            .associateBy { it.id }

    override fun findAll(): List<InvoiceRecord> = invoices.selectAllInvoices(::toInvoiceRecord).executeAsList()

    override fun firstBySourceDocument(documentId: Long): InvoiceRecord? = firstBySourceDocuments(listOf(documentId))[documentId]

    /** Rows arrive in id order within a chunk and a document's rows share one chunk, so the first seen is the earliest. */
    override fun firstBySourceDocuments(documentIds: Collection<Long>): Map<Long, InvoiceRecord> {
        val byDocument = LinkedHashMap<Long, InvoiceRecord>()
        chunked(documentIds).forEach { chunk ->
            invoices.selectInvoicesBySourceDocuments(chunk, ::toInvoiceRecord).executeAsList().forEach { invoice ->
                val documentId = invoice.sourceDocumentId ?: return@forEach
                byDocument.putIfAbsent(documentId, invoice)
            }
        }
        return byDocument
    }

    override fun linesFor(ids: Collection<Long>): Map<Long, List<InvoiceLineRecord>> =
        chunked(ids)
            .flatMap { chunk -> children.selectLinesByInvoiceIds(chunk, ::toLineRecord).executeAsList() }
            .groupBy { it.invoiceId }

    override fun vatBreakdownFor(ids: Collection<Long>): Map<Long, List<InvoiceVatBreakdownRecord>> =
        chunked(ids)
            .flatMap { chunk -> children.selectVatBreakdownByInvoiceIds(chunk, ::toVatBreakdownRecord).executeAsList() }
            .groupBy { it.invoiceId }

    override fun allowancesChargesFor(ids: Collection<Long>): Map<Long, List<InvoiceAllowanceChargeRecord>> =
        chunked(ids)
            .flatMap { chunk -> children.selectAllowancesChargesByInvoiceIds(chunk, ::toAllowanceChargeRecord).executeAsList() }
            .groupBy { it.invoiceId }

    override fun bookingsFor(ids: Collection<Long>): Map<Long, InvoiceBookingRecord> =
        chunked(ids)
            .flatMap { chunk -> children.selectBookingsByInvoiceIds(chunk, ::toBookingRecord).executeAsList() }
            .associateBy { it.invoiceId }

    /** Chunks are concatenated and re-sorted, so the whole list is in id order however many chunks it took. */
    override fun stornoKeysOnDocuments(documentIds: Collection<Long>): List<InvoiceStornoKey> =
        chunked(documentIds)
            .flatMap { chunk -> lists.selectStornoKeysOnDocuments(chunk, ::InvoiceStornoKey).executeAsList() }
            .sortedBy { it.id }

    override fun hasAllocations(id: Long): Boolean = lists.countAllocationsForInvoice(id).executeAsOne() > 0L

    override fun byReviewState(
        reviewed: Boolean?,
        limit: Int,
        offset: Long,
    ): List<InvoiceRecord> =
        lists
            .selectByReviewState(reviewedFlag(reviewed), limit.toLong(), offset, ::toInvoiceRecord)
            .executeAsList()

    override fun countByReviewState(reviewed: Boolean?): Long = lists.countByReviewState(reviewedFlag(reviewed)).executeAsOne()

    override fun uncapturedDocuments(
        limit: Int,
        offset: Long,
    ): List<UncapturedInvoiceDocument> =
        lists
            .selectUncapturedDocuments(limit.toLong(), offset, ::UncapturedInvoiceDocument)
            .executeAsList()

    override fun countUncapturedDocuments(): Long = lists.countUncapturedDocuments().executeAsOne()

    override fun issuedBetween(
        from: LocalDateTime,
        to: LocalDateTime,
    ): List<InvoiceRecord> = lists.selectIssuedBetween(from, to, ::toInvoiceRecord).executeAsList()

    /** The three-state text flag of the review queries: null = both, `Y` = reviewed, `N` = unreviewed. */
    private fun reviewedFlag(reviewed: Boolean?): String? = reviewed?.let { if (it) "Y" else "N" }

    /** Stamps `updated_at` (a child replacement is a change to the invoice); zero rows is the missing-invoice refusal. */
    private fun touchOrRefuse(id: Long) {
        if (invoices.touchInvoice(updatedAt = clock(), id = id).value == 0L) throw NoSuchElementException("Invoice not found: $id")
    }

    private fun chunked(ids: Collection<Long>): List<List<Long>> = ids.distinct().chunked(IN_LIST_CHUNK)

    /** The 27 header columns in the engine's types; the one place insert and update take them from. */
    private fun toHeaderBindings(header: InvoiceHeader) =
        HeaderBindings(
            eInvoiceFormat = header.eInvoiceFormat,
            extractionSource = header.extractionSource,
            invoiceNumber = header.invoiceNumber,
            issueDate = header.issueDate,
            dueDate = header.dueDate,
            deliveryDate = header.deliveryDate,
            currency = header.currency,
            invoiceTypeCode = header.invoiceTypeCode,
            precedingInvoiceReference = header.precedingInvoiceReference,
            buyerReference = header.buyerReference,
            sellerName = header.sellerName,
            sellerVatId = header.sellerVatId,
            sellerTaxNumber = header.sellerTaxNumber,
            sellerStreet = header.sellerStreet,
            sellerZip = header.sellerZip,
            sellerCity = header.sellerCity,
            sellerCountry = header.sellerCountry,
            sellerPhone = header.sellerPhone,
            sellerEmail = header.sellerEmail,
            paymentIban = header.paymentIban,
            paymentReference = header.paymentReference,
            paymentTermsText = header.paymentTermsText,
            lineNetTotal = header.lineNetTotal?.let(::toMoney),
            taxExclusiveTotal = header.taxExclusiveTotal?.let(::toMoney),
            taxTotal = header.taxTotal?.let(::toMoney),
            taxInclusiveTotal = header.taxInclusiveTotal?.let(::toMoney),
            amountDue = header.amountDue?.let(::toMoney),
        )

    /** [InvoiceHeader] with its money as [Decimal]: what the generated insert and update take. */
    private data class HeaderBindings(
        val eInvoiceFormat: String?,
        val extractionSource: String,
        val invoiceNumber: String?,
        val issueDate: LocalDateTime?,
        val dueDate: LocalDateTime?,
        val deliveryDate: LocalDateTime?,
        val currency: String,
        val invoiceTypeCode: String,
        val precedingInvoiceReference: String?,
        val buyerReference: String?,
        val sellerName: String?,
        val sellerVatId: String?,
        val sellerTaxNumber: String?,
        val sellerStreet: String?,
        val sellerZip: String?,
        val sellerCity: String?,
        val sellerCountry: String?,
        val sellerPhone: String?,
        val sellerEmail: String?,
        val paymentIban: String?,
        val paymentReference: String?,
        val paymentTermsText: String?,
        val lineNetTotal: Decimal?,
        val taxExclusiveTotal: Decimal?,
        val taxTotal: Decimal?,
        val taxInclusiveTotal: Decimal?,
        val amountDue: Decimal?,
    )

    @Suppress("LongParameterList", "LongMethod")
    private fun toInvoiceRecord(
        id: Long,
        sourceDocumentId: Long?,
        supplierId: Long?,
        contractId: Long?,
        eInvoiceFormat: String?,
        extractionSource: String,
        invoiceNumber: String?,
        issueDate: LocalDateTime?,
        dueDate: LocalDateTime?,
        deliveryDate: LocalDateTime?,
        currency: String,
        invoiceTypeCode: String,
        precedingInvoiceReference: String?,
        buyerReference: String?,
        sellerName: String?,
        sellerVatId: String?,
        sellerTaxNumber: String?,
        sellerStreet: String?,
        sellerZip: String?,
        sellerCity: String?,
        sellerCountry: String?,
        sellerPhone: String?,
        sellerEmail: String?,
        paymentIban: String?,
        paymentReference: String?,
        paymentTermsText: String?,
        lineNetTotal: Decimal?,
        taxExclusiveTotal: Decimal?,
        taxTotal: Decimal?,
        taxInclusiveTotal: Decimal?,
        amountDue: Decimal?,
        openAmount: Decimal?,
        createdAt: LocalDateTime,
        updatedAt: LocalDateTime?,
        reviewedAt: LocalDateTime?,
    ) = InvoiceRecord(
        id = id,
        sourceDocumentId = sourceDocumentId,
        supplierId = supplierId,
        contractId = contractId,
        header =
            InvoiceHeader(
                eInvoiceFormat = eInvoiceFormat,
                extractionSource = extractionSource,
                invoiceNumber = invoiceNumber,
                issueDate = issueDate,
                dueDate = dueDate,
                deliveryDate = deliveryDate,
                currency = currency,
                invoiceTypeCode = invoiceTypeCode,
                precedingInvoiceReference = precedingInvoiceReference,
                buyerReference = buyerReference,
                sellerName = sellerName,
                sellerVatId = sellerVatId,
                sellerTaxNumber = sellerTaxNumber,
                sellerStreet = sellerStreet,
                sellerZip = sellerZip,
                sellerCity = sellerCity,
                sellerCountry = sellerCountry,
                sellerPhone = sellerPhone,
                sellerEmail = sellerEmail,
                paymentIban = paymentIban,
                paymentReference = paymentReference,
                paymentTermsText = paymentTermsText,
                lineNetTotal = lineNetTotal?.let(::toDecimal),
                taxExclusiveTotal = taxExclusiveTotal?.let(::toDecimal),
                taxTotal = taxTotal?.let(::toDecimal),
                taxInclusiveTotal = taxInclusiveTotal?.let(::toDecimal),
                amountDue = amountDue?.let(::toDecimal),
            ),
        openAmount = openAmount?.let(::toDecimal),
        createdAt = createdAt,
        updatedAt = updatedAt,
        reviewedAt = reviewedAt,
    )

    @Suppress("LongParameterList")
    private fun toLineRecord(
        id: Long,
        invoiceId: Long,
        lineId: String,
        itemName: String,
        itemDescription: String?,
        quantity: Decimal,
        unitCode: String,
        netUnitPrice: Decimal,
        lineNetAmount: Decimal,
        vatCategoryCode: String,
        vatRate: Decimal,
        sellerItemId: String?,
        buyerItemId: String?,
        itemStandardId: String?,
    ) = InvoiceLineRecord(
        id = id,
        invoiceId = invoiceId,
        lineId = lineId,
        itemName = itemName,
        itemDescription = itemDescription,
        quantity = toDecimal(quantity),
        unitCode = unitCode,
        netUnitPrice = toDecimal(netUnitPrice),
        lineNetAmount = toDecimal(lineNetAmount),
        vatCategoryCode = vatCategoryCode,
        vatRate = toDecimal(vatRate),
        sellerItemId = sellerItemId,
        buyerItemId = buyerItemId,
        itemStandardId = itemStandardId,
    )

    @Suppress("LongParameterList")
    private fun toVatBreakdownRecord(
        id: Long,
        invoiceId: Long,
        vatCategoryCode: String,
        vatRate: Decimal,
        taxableAmount: Decimal,
        vatAmount: Decimal,
        exemptionReasonCode: String?,
        exemptionReasonText: String?,
        description: String?,
    ) = InvoiceVatBreakdownRecord(
        id = id,
        invoiceId = invoiceId,
        vatCategoryCode = vatCategoryCode,
        vatRate = toDecimal(vatRate),
        taxableAmount = toDecimal(taxableAmount),
        vatAmount = toDecimal(vatAmount),
        exemptionReasonCode = exemptionReasonCode,
        exemptionReasonText = exemptionReasonText,
        description = description,
    )

    @Suppress("LongParameterList")
    private fun toAllowanceChargeRecord(
        id: Long,
        invoiceId: Long,
        isCharge: Boolean,
        amount: Decimal,
        baseAmount: Decimal?,
        percentage: Decimal?,
        reasonCode: String?,
        reasonText: String?,
        vatCategoryCode: String,
        vatRate: Decimal,
    ) = InvoiceAllowanceChargeRecord(
        id = id,
        invoiceId = invoiceId,
        isCharge = isCharge,
        amount = toDecimal(amount),
        baseAmount = baseAmount?.let(::toDecimal),
        percentage = percentage?.let(::toDecimal),
        reasonCode = reasonCode,
        reasonText = reasonText,
        vatCategoryCode = vatCategoryCode,
        vatRate = toDecimal(vatRate),
    )

    @Suppress("LongParameterList")
    private fun toBookingRecord(
        id: Long,
        invoiceId: Long,
        accountNo: String?,
        bpAccountNo: String?,
        buCode: String?,
        bookingText: String?,
        costCategoryId: String?,
        costCategoryId2: String?,
        costAmount: Decimal?,
        typeOfReceivable: String?,
        paymentDunningBlock: Boolean,
        paidAt: LocalDateTime?,
    ) = InvoiceBookingRecord(
        id = id,
        invoiceId = invoiceId,
        accountNo = accountNo,
        bpAccountNo = bpAccountNo,
        buCode = buCode,
        bookingText = bookingText,
        costCategoryId = costCategoryId,
        costCategoryId2 = costCategoryId2,
        costAmount = costAmount?.let(::toDecimal),
        typeOfReceivable = typeOfReceivable,
        paymentDunningBlock = paymentDunningBlock,
        paidAt = paidAt,
    )

    /** The one write conversion: [BigDecimal] to the engine's [Decimal]; the adapter rounds to the column scale. */
    private fun toMoney(value: BigDecimal): Decimal = Decimal.parse(value.toPlainString())

    /** The one read conversion: the stored [Decimal] (at the column scale) to [BigDecimal], keeping the scale. */
    private fun toDecimal(value: Decimal): BigDecimal = BigDecimal(value.toPlainString())

    private companion object {
        const val IN_LIST_CHUNK = 500
    }
}
