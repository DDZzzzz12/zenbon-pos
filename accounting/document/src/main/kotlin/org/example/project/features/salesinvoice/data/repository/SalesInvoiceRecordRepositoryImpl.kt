package org.example.project.features.salesinvoice.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.accounting.db.Sales_invoice
import org.example.project.accounting.db.Sales_invoice_allowance_charge
import org.example.project.accounting.db.Sales_invoice_booking
import org.example.project.accounting.db.Sales_invoice_line
import org.example.project.accounting.db.Sales_invoice_vat_breakdown
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.UniqueKey
import org.example.project.features.debtor.data.repository.DebtorRepositoryImpl
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.partner.data.repository.BusinessPartnerRepositoryImpl
import org.example.project.features.salesinvoice.domain.models.NewSalesInvoice
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceAggregate
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceAllowanceChargeRecord
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceBookingRecord
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceIssueSettlement
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceLineRecord
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceListFilter
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceParty
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceRecord
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceSellerSnapshot
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceTotals
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceTseSnapshot
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceVatBreakdownRecord
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
import org.example.project.features.salesinvoice.domain.service.StandaloneInvoiceContent
import org.example.project.money.Decimal
import java.math.BigDecimal
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * The partial unique index that allows one non-cancelled invoice per bill. A raced second from-bill draft violates
 * it on every engine that builds the index (SQLite, PostgreSQL); the service maps that to its "already invoiced" 409.
 */
val ONE_LIVE_PER_BILL_KEY = UniqueKey("sales_invoice", listOf("bill_id"), "sales_invoice_one_live_per_bill")

/**
 * [SalesInvoiceRecordRepository] on any [DatabaseEngine] (SQLite or PostgreSQL) through the shared `SalesInvoice.sq`
 * queries. Never opens a transaction and catches nothing. `created_at`/`updated_at` are stamped from [clock].
 *
 * Money crosses into the records as [BigDecimal] at the column scale (the adapters decode at it) and is written as
 * [Decimal], which the adapter rounds HALF_UP to the column scale (4 for amounts, 2 for rates and percentages). The
 * aggregate's debtor is read through [debtors] (its party joined); the default builds one on the same engine.
 */
@OptIn(ExperimentalUuidApi::class)
class SalesInvoiceRecordRepositoryImpl(
    private val engine: DatabaseEngine,
    private val clock: () -> LocalDateTime,
    private val debtors: DebtorRepository = DebtorRepositoryImpl(engine, clock, BusinessPartnerRepositoryImpl(engine, clock)),
) : SalesInvoiceRecordRepository {
    private val queries = AccountingDatabases.create(engine.driver).salesInvoiceQueries

    override fun createDraft(invoice: NewSalesInvoice): SalesInvoiceRecord {
        insertHeader(invoice)
        val id = engine.sql.lastInsertId()
        invoice.lines.forEach { line ->
            queries.insertLine(
                salesInvoiceId = id,
                lineNo = line.lineNo.toLong(),
                itemName = line.itemName,
                itemDescription = line.itemDescription,
                quantity = toMoney(line.quantity),
                unitCode = line.unitCode,
                netUnitPrice = toMoney(line.netUnitPrice),
                lineNetAmount = toMoney(line.lineNetAmount),
                vatRate = toMoney(line.vatRate),
                vatCategoryCode = line.vatCategoryCode,
                vatAmount = toMoney(line.vatAmount),
                lineGrossAmount = toMoney(line.lineGrossAmount),
                grossUnitPrice = toMoney(line.grossUnitPrice),
                sourceOrderItemId = line.sourceOrderItemId,
            )
        }
        invoice.vatRows.forEach { row ->
            queries.insertVatRow(
                salesInvoiceId = id,
                vatCategoryCode = row.vatCategoryCode,
                vatRate = toMoney(row.vatRate),
                taxableAmount = toMoney(row.taxableAmount),
                vatAmount = toMoney(row.vatAmount),
                exemptionReasonText = row.exemptionReasonText,
            )
        }
        invoice.allowances.forEach { allowance ->
            queries.insertAllowance(
                salesInvoiceId = id,
                position = allowance.position.toLong(),
                isCharge = allowance.isCharge,
                amount = toMoney(allowance.amount),
                baseAmount = allowance.baseAmount?.let(::toMoney),
                percentage = allowance.percentage?.let(::toMoney),
                vatCategoryCode = allowance.vatCategoryCode,
                vatRate = toMoney(allowance.vatRate),
                vatAmount = toMoney(allowance.vatAmount),
                grossAmount = toMoney(allowance.grossAmount),
                reasonText = allowance.reasonText,
                reasonCode = allowance.reasonCode,
                billPromotionId = allowance.billPromotionId,
            )
        }
        return checkNotNull(findById(id)) { "Inserted sales invoice not found" }
    }

    override fun findById(id: Long): SalesInvoiceRecord? = queries.selectById(id).executeAsOneOrNull()?.let(::toRecord)

    override fun findByIds(ids: Collection<Long>): Map<Long, SalesInvoiceRecord> =
        ids
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectByIds(chunk).executeAsList() }
            .map(::toRecord)
            .associateBy { it.id }

    override fun setOpenAmount(
        id: Long,
        openAmount: BigDecimal?,
    ) {
        queries.setOpenAmount(openAmount = openAmount?.let(::toMoney), id = id)
    }

    override fun loadAggregate(id: Long): SalesInvoiceAggregate? {
        val header = findById(id) ?: return null
        return SalesInvoiceAggregate(
            header = header,
            lines = queries.selectLines(id).executeAsList().map(::toLineRecord),
            vatBreakdown = queries.selectVatRows(id).executeAsList().map(::toVatRecord),
            allowances = queries.selectAllowances(id).executeAsList().map(::toAllowanceRecord),
            booking = queries.selectBooking(id).executeAsOneOrNull()?.let(::toBookingRecord),
            preceding = header.precedingSalesInvoiceId?.let(::findById),
            debtor = header.debtorId?.let(debtors::findById),
        )
    }

    override fun liveForBill(billId: Long): SalesInvoiceRecord? = queries.selectLiveForBill(billId).executeAsOneOrNull()?.let(::toRecord)

    override fun hasLiveInvoiceForBill(
        billId: Long,
        excludingInvoiceId: Long?,
    ): Boolean =
        queries
            .countLiveForBillExcluding(
                billId = billId,
                anyInvoice = flag(excludingInvoiceId == null),
                excludingId = excludingInvoiceId ?: PLACEHOLDER_ID,
            ).executeAsOne() > 0

    override fun billLinksFor(invoiceIds: Collection<Long>): Map<Long, Long?> =
        invoiceIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectBillLinks(chunk) { id, billId -> id to billId }.executeAsList() }
            .toMap()

    override fun replaceDraftContent(
        id: Long,
        content: StandaloneInvoiceContent,
    ): Boolean {
        val updated =
            queries
                .updateDraftContent(
                    buyerName = content.buyerName.trim(),
                    buyerVatId = content.buyerVatId.trimmedOrNull(),
                    buyerStreet = content.buyerStreet.trimmedOrNull(),
                    buyerZip = content.buyerZip.trimmedOrNull(),
                    buyerCity = content.buyerCity.trimmedOrNull(),
                    buyerCountry = content.buyerCountry.trimmedOrNull(),
                    buyerEmail = content.buyerEmail.trimmedOrNull(),
                    serviceDate = content.serviceDate,
                    dueDate = content.dueDate,
                    paymentTermsText = content.paymentTermsText.trimmedOrNull(),
                    notes = content.notes.trimmedOrNull(),
                    lineNetTotal = toMoney(content.lineNetTotal),
                    taxTotal = toMoney(content.taxTotal),
                    taxInclusiveTotal = toMoney(content.taxInclusiveTotal),
                    updatedAt = clock(),
                    id = id,
                ).value > 0L
        if (!updated) return false
        // The children are deleted and rewritten in the caller's transaction — a replace, not a merge.
        queries.deleteLines(id)
        queries.deleteVatRows(id)
        queries.deleteAllowances(id)
        content.lines.forEachIndexed { index, line ->
            queries.insertLine(
                salesInvoiceId = id,
                lineNo = (index + 1).toLong(),
                itemName = line.itemName,
                itemDescription = line.itemDescription,
                quantity = toMoney(line.quantity),
                unitCode = line.unitCode,
                netUnitPrice = toMoney(line.netUnitPrice),
                lineNetAmount = toMoney(line.lineNetAmount),
                vatRate = toMoney(line.vatRate),
                vatCategoryCode = line.vatCategoryCode,
                vatAmount = toMoney(line.vatAmount),
                lineGrossAmount = toMoney(line.lineGrossAmount),
                grossUnitPrice = toMoney(line.grossUnitPrice),
                sourceOrderItemId = null,
            )
        }
        content.vatRows.forEach { row ->
            queries.insertVatRow(
                salesInvoiceId = id,
                vatCategoryCode = row.vatCategoryCode,
                vatRate = toMoney(row.vatRatePercent),
                taxableAmount = toMoney(row.taxableAmount),
                vatAmount = toMoney(row.vatAmount),
                exemptionReasonText = null,
            )
        }
        return true
    }

    override fun deleteDraft(id: Long): Boolean = queries.deleteDraft(id).value > 0L

    override fun upsertBooking(
        invoiceId: Long,
        revenueAccountNo: String?,
        buCode: String?,
    ) {
        val exists = queries.selectBooking(invoiceId).executeAsOneOrNull() != null
        if (exists) {
            queries.updateBooking(revenueAccountNo.trimmedOrNull(), buCode.trimmedOrNull(), invoiceId)
        } else if (revenueAccountNo != null || buCode != null) {
            queries.insertBooking(invoiceId, revenueAccountNo.trimmedOrNull(), buCode.trimmedOrNull())
        }
    }

    override fun list(
        filter: SalesInvoiceListFilter,
        limit: Int,
        offset: Long,
    ): List<SalesInvoiceRecord> =
        queries
            .selectPage(
                status = filter.status,
                invoiceTypeCode = filter.invoiceTypeCode,
                anyResidual = flag(!filter.open),
                overdueBefore = filter.overdueBefore,
                anyDebtor = flag(filter.debtorId == null),
                debtorId = filter.debtorId ?: PLACEHOLDER_ID,
                limit = limit.toLong(),
                offset = offset,
            ).executeAsList()
            .map(::toRecord)

    override fun count(filter: SalesInvoiceListFilter): Long =
        queries
            .countPage(
                status = filter.status,
                invoiceTypeCode = filter.invoiceTypeCode,
                anyResidual = flag(!filter.open),
                overdueBefore = filter.overdueBefore,
                anyDebtor = flag(filter.debtorId == null),
                debtorId = filter.debtorId ?: PLACEHOLDER_ID,
            ).executeAsOne()

    override fun standaloneBookedBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<SalesInvoiceRecord> = queries.selectStandaloneBookedBetween(start, end).executeAsList().map(::toRecord)

    override fun markIssued(
        id: Long,
        invoiceNumber: String,
        issuedBy: UUID?,
    ): Boolean {
        require(invoiceNumber.isNotBlank()) { "Invoice number must not be blank" }
        val at = clock()
        return queries
            .markIssued(
                invoiceNumber = invoiceNumber,
                issuedAt = at,
                issuedBy = issuedBy?.toKotlinUuid(),
                updatedAt = at,
                id = id,
            ).value > 0L
    }

    override fun markCancelled(
        id: Long,
        cancelledBy: UUID?,
        reason: String?,
    ): Boolean {
        val at = clock()
        return queries
            .markCancelled(
                cancelledAt = at,
                cancelledBy = cancelledBy?.toKotlinUuid(),
                cancellationReason = reason.trimmedOrNull(),
                updatedAt = at,
                id = id,
            ).value > 0L
    }

    override fun applyIssueSettlement(
        id: Long,
        settlement: SalesInvoiceIssueSettlement,
    ) {
        queries.applyIssueSettlement(
            revenueOrigin = settlement.revenueOrigin.name,
            prepaidAmount = settlement.prepaidAmount?.let(::toMoney),
            amountDue = settlement.amountDue?.let(::toMoney),
            openAmount = settlement.openAmount?.let(::toMoney),
            notes = settlement.notes,
            paymentReference = settlement.paymentReference,
            tseQrCodePayload = settlement.tseQrCodePayload,
            updatedAt = clock(),
            id = id,
        )
    }

    override fun linkDocument(
        id: Long,
        documentId: Long,
    ) {
        queries.linkDocument(documentId = documentId, id = id)
    }

    override fun insertBooking(
        invoiceId: Long,
        revenueAccountNo: String?,
        buCode: String?,
    ) {
        queries.insertBooking(invoiceId, revenueAccountNo, buCode)
    }

    override fun countIssuedWithoutDocument(): Long = queries.countIssuedWithoutDocument().executeAsOne()

    private fun insertHeader(invoice: NewSalesInvoice) {
        val totals = invoice.totals
        val tse = invoice.tse
        queries.insertInvoice(
            shopId = invoice.shopId,
            revenueOrigin = invoice.revenueOrigin.name,
            invoiceTypeCode = invoice.invoiceTypeCode,
            precedingSalesInvoiceId = invoice.precedingSalesInvoiceId,
            billId = invoice.billId,
            debtorId = invoice.debtorId,
            buyerName = invoice.buyer.name,
            buyerVatId = invoice.buyer.vatId,
            buyerStreet = invoice.buyer.street,
            buyerZip = invoice.buyer.zip,
            buyerCity = invoice.buyer.city,
            buyerCountry = invoice.buyer.country,
            buyerEmail = invoice.buyer.email,
            sellerName = invoice.seller.name,
            sellerVatId = invoice.seller.vatId,
            sellerTaxNumber = invoice.seller.taxNumber,
            sellerStreet = invoice.seller.street,
            sellerZip = invoice.seller.zip,
            sellerCity = invoice.seller.city,
            sellerCountry = invoice.seller.country,
            issueDate = invoice.issueDate,
            serviceDate = invoice.serviceDate,
            dueDate = invoice.dueDate,
            currency = invoice.currency,
            lineNetTotal = totals.lineNetTotal?.let(::toMoney),
            allowanceTotal = totals.allowanceTotal?.let(::toMoney),
            chargeTotal = totals.chargeTotal?.let(::toMoney),
            taxExclusiveTotal = totals.taxExclusiveTotal?.let(::toMoney),
            taxTotal = totals.taxTotal?.let(::toMoney),
            taxInclusiveTotal = totals.taxInclusiveTotal?.let(::toMoney),
            prepaidAmount = totals.prepaidAmount?.let(::toMoney),
            amountDue = totals.amountDue?.let(::toMoney),
            openAmount = totals.openAmount?.let(::toMoney),
            paymentTermsText = invoice.paymentTermsText,
            notes = invoice.notes,
            tseSerialNumber = tse.serialNumber,
            tseTransactionNumber = tse.transactionNumber,
            tseSignatureCounter = tse.signatureCounter,
            tseSignature = tse.signature,
            tseSignatureAlgorithm = tse.signatureAlgorithm,
            tseLogTimeFormat = tse.logTimeFormat,
            tseProcessType = tse.processType,
            tseStartTime = tse.startTime,
            tseEndTime = tse.endTime,
            tseTimestamp = tse.timestamp,
            tseStartTimestamp = tse.startTimestamp,
            tseQrCodePayload = tse.qrCodePayload,
            createdAt = clock(),
        )
    }

    private fun toRecord(row: Sales_invoice): SalesInvoiceRecord =
        SalesInvoiceRecord(
            id = row.id,
            shopId = row.shop_id,
            invoiceNumber = row.invoice_number,
            status = SalesInvoiceStatus.valueOf(row.status),
            revenueOrigin = RevenueOrigin.valueOf(row.revenue_origin),
            invoiceTypeCode = row.invoice_type_code,
            precedingSalesInvoiceId = row.preceding_sales_invoice_id,
            billId = row.bill_id,
            debtorId = row.debtor_id,
            buyer =
                SalesInvoiceParty(
                    name = row.buyer_name,
                    vatId = row.buyer_vat_id,
                    street = row.buyer_street,
                    zip = row.buyer_zip,
                    city = row.buyer_city,
                    country = row.buyer_country,
                    email = row.buyer_email,
                ),
            seller =
                SalesInvoiceSellerSnapshot(
                    name = row.seller_name,
                    vatId = row.seller_vat_id,
                    taxNumber = row.seller_tax_number,
                    street = row.seller_street,
                    zip = row.seller_zip,
                    city = row.seller_city,
                    country = row.seller_country,
                ),
            issueDate = row.issue_date,
            serviceDate = row.service_date,
            dueDate = row.due_date,
            currency = row.currency,
            totals =
                SalesInvoiceTotals(
                    lineNetTotal = row.line_net_total?.let(::toDecimal),
                    allowanceTotal = row.allowance_total?.let(::toDecimal),
                    chargeTotal = row.charge_total?.let(::toDecimal),
                    taxExclusiveTotal = row.tax_exclusive_total?.let(::toDecimal),
                    taxTotal = row.tax_total?.let(::toDecimal),
                    taxInclusiveTotal = row.tax_inclusive_total?.let(::toDecimal),
                    prepaidAmount = row.prepaid_amount?.let(::toDecimal),
                    amountDue = row.amount_due?.let(::toDecimal),
                    openAmount = row.open_amount?.let(::toDecimal),
                ),
            paymentTermsText = row.payment_terms_text,
            paymentReference = row.payment_reference,
            notes = row.notes,
            tse =
                SalesInvoiceTseSnapshot(
                    serialNumber = row.tse_serial_number,
                    transactionNumber = row.tse_transaction_number,
                    signatureCounter = row.tse_signature_counter,
                    signature = row.tse_signature,
                    signatureAlgorithm = row.tse_signature_algorithm,
                    logTimeFormat = row.tse_log_time_format,
                    processType = row.tse_process_type,
                    startTime = row.tse_start_time,
                    endTime = row.tse_end_time,
                    timestamp = row.tse_timestamp,
                    startTimestamp = row.tse_start_timestamp,
                    qrCodePayload = row.tse_qr_code_payload,
                ),
            issuedAt = row.issued_at,
            issuedBy = row.issued_by?.toJavaUuid(),
            cancelledAt = row.cancelled_at,
            cancelledBy = row.cancelled_by?.toJavaUuid(),
            cancellationReason = row.cancellation_reason,
            documentId = row.document_id,
            createdAt = row.created_at,
            updatedAt = row.updated_at,
        )

    private fun toLineRecord(row: Sales_invoice_line) =
        SalesInvoiceLineRecord(
            id = row.id,
            salesInvoiceId = row.sales_invoice_id,
            lineNo = row.line_no.toInt(),
            itemName = row.item_name,
            itemDescription = row.item_description,
            quantity = toDecimal(row.quantity),
            unitCode = row.unit_code,
            netUnitPrice = toDecimal(row.net_unit_price),
            lineNetAmount = toDecimal(row.line_net_amount),
            vatRate = toDecimal(row.vat_rate),
            vatCategoryCode = row.vat_category_code,
            vatAmount = toDecimal(row.vat_amount),
            lineGrossAmount = toDecimal(row.line_gross_amount),
            grossUnitPrice = toDecimal(row.gross_unit_price),
            sourceOrderItemId = row.source_order_item_id,
        )

    private fun toVatRecord(row: Sales_invoice_vat_breakdown) =
        SalesInvoiceVatBreakdownRecord(
            id = row.id,
            salesInvoiceId = row.sales_invoice_id,
            vatCategoryCode = row.vat_category_code,
            vatRate = toDecimal(row.vat_rate),
            taxableAmount = toDecimal(row.taxable_amount),
            vatAmount = toDecimal(row.vat_amount),
            exemptionReasonText = row.exemption_reason_text,
        )

    private fun toAllowanceRecord(row: Sales_invoice_allowance_charge) =
        SalesInvoiceAllowanceChargeRecord(
            id = row.id,
            salesInvoiceId = row.sales_invoice_id,
            position = row.position.toInt(),
            isCharge = row.is_charge,
            amount = toDecimal(row.amount),
            baseAmount = row.base_amount?.let(::toDecimal),
            percentage = row.percentage?.let(::toDecimal),
            vatCategoryCode = row.vat_category_code,
            vatRate = toDecimal(row.vat_rate),
            vatAmount = toDecimal(row.vat_amount),
            grossAmount = toDecimal(row.gross_amount),
            reasonText = row.reason_text,
            reasonCode = row.reason_code,
            billPromotionId = row.bill_promotion_id,
        )

    private fun toBookingRecord(row: Sales_invoice_booking) =
        SalesInvoiceBookingRecord(
            id = row.id,
            salesInvoiceId = row.sales_invoice_id,
            bpAccountNo = row.bp_account_no,
            revenueAccountNo = row.revenue_account_no,
            buCode = row.bu_code,
            costCenter = row.cost_center,
            bookingText = row.booking_text,
            postedAt = row.posted_at,
        )

    private fun String?.trimmedOrNull(): String? = this?.trim()?.ifBlank { null }

    /** The integer "no filter" flag of the shared queries: 1 = the filter is off. */
    private fun flag(off: Boolean): Long = if (off) 1L else 0L

    /** The one write conversion: [BigDecimal] to the engine's [Decimal]; the adapter rounds to the column scale. */
    private fun toMoney(value: BigDecimal): Decimal = Decimal.parse(value.toPlainString())

    /** The one read conversion: the stored [Decimal] (at the column scale) to [BigDecimal], keeping the scale. */
    private fun toDecimal(value: Decimal): BigDecimal = BigDecimal(value.toPlainString())

    private companion object {
        const val IN_LIST_CHUNK = 500

        /** Bound when an id filter is off; never matches, ids are positive. */
        const val PLACEHOLDER_ID = 0L
    }
}
