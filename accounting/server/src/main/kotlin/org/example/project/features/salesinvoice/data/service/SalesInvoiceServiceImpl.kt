package org.example.project.features.salesinvoice.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.getArNumbering
import org.example.project.core.domain.dto.salesinvoice.ArNumberingConfigDto
import org.example.project.core.domain.dto.salesinvoice.SalesInvoiceDto
import org.example.project.core.domain.enums.salesinvoice.EInvoiceFormatPreference
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.core.locks.AccountingLocks
import org.example.project.db.DbErrors
import org.example.project.db.Transactor
import org.example.project.db.WriteLock
import org.example.project.features.allocation.data.repository.OverdueCutoff
import org.example.project.features.allocation.data.service.AllocationWriter
import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.allocation.domain.models.NewAllocation
import org.example.project.features.debtor.domain.models.DebtorRecord
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.salesinvoice.data.repository.ONE_LIVE_PER_BILL_KEY
import org.example.project.features.salesinvoice.domain.models.NewSalesInvoice
import org.example.project.features.salesinvoice.domain.models.NewSalesInvoiceAllowance
import org.example.project.features.salesinvoice.domain.models.NewSalesInvoiceLine
import org.example.project.features.salesinvoice.domain.models.NewSalesInvoiceVatRow
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceAggregate
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceIssueSettlement
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceListFilter
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceParty
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceRecord
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceSellerSnapshot
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceTotals
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceTseSnapshot
import org.example.project.features.salesinvoice.domain.repository.ArNumberSequenceRepository
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
import org.example.project.features.salesinvoice.domain.service.ArNumberingPolicy
import org.example.project.features.salesinvoice.domain.service.BillInvoiceSource
import org.example.project.features.salesinvoice.domain.service.BillInvoiceabilityFacts
import org.example.project.features.salesinvoice.domain.service.BillInvoiceabilityGuard
import org.example.project.features.salesinvoice.domain.service.BillToInvoiceMapper
import org.example.project.features.salesinvoice.domain.service.DraftInvoiceContent
import org.example.project.features.salesinvoice.domain.service.DraftTseBlock
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.features.salesinvoice.domain.service.InvoiceSeller
import org.example.project.features.salesinvoice.domain.service.MappedLines
import org.example.project.features.salesinvoice.domain.service.ReceivableSettlement
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceAllowanceContent
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceContent
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceLineContent
import org.example.project.features.salesinvoice.domain.service.SalesInvoicePdfAllowance
import org.example.project.features.salesinvoice.domain.service.SalesInvoicePdfData
import org.example.project.features.salesinvoice.domain.service.SalesInvoicePdfLine
import org.example.project.features.salesinvoice.domain.service.SalesInvoicePdfVatRow
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceService
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceValidator
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceVatContent
import org.example.project.features.salesinvoice.domain.service.StandaloneInvoiceContent
import org.example.project.features.salesinvoice.domain.service.StandaloneInvoiceMapper
import org.example.project.features.salesinvoice.domain.service.toInvoiceSeller
import org.example.project.features.salesinvoice.einvoice.SalesInvoiceEInvoiceRules
import org.example.project.features.salesinvoice.mapper.toDto
import org.example.project.features.salesinvoice.mapper.toListItemDto
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.terminal.domain.requireSigningTerminal
import org.example.project.infrastructure.errors.PosException
import org.example.project.pdf.generator.renderSalesInvoicePdf
import org.example.project.pdf.generator.renderSalesInvoiceZugferdPdf
import org.example.project.pdf.util.FileStorageHelper
import org.example.project.utils.builder.tse.toTseReceiptData
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.log.AuditEntityRef
import java.io.File
import java.math.BigDecimal
import java.util.UUID

/**
 * Sequences the pieces built in this slice. The only rule it owns is the **order** inside [issue]:
 * validate, then take a number, then freeze. Any other order turns a content mistake into a
 * permanent gap in a §14 sequence.
 *
 * The draft paths (from-bill and standalone create, edit, delete), the reads, the reprint, the issue and the cancel run
 * on [tx] over the record repositories ([invoices], [debtors], [shops], [documents]) and the bill facts port
 * ([billFacts]). Issue and cancel are each **one** write transaction that draws the number, freezes the invoice with a
 * compare-and-set, renders the PDF and archives it through the blocking [archiver]; cancel is audited through
 * [auditor]. The till settlement is one write transaction over the same repositories, the terminal and employee
 * records ([terminals], [employees]) and ecr's bill ports behind [clearingBills]; the clearing bill is signed after
 * commit through ecr's `BillSigner` ([ClearingBillWriter.sign]). The settlement and the cancel take
 * `AccountingLocks.ALLOCATION_LEDGER` as the first statement of their transaction ([writeLock]), before any residual
 * or status read and before the AR number row or ecr's bill-number month row.
 */
@Suppress("LongParameterList")
class SalesInvoiceServiceImpl(
    private val numbers: ArNumberSequenceRepository,
    private val billFacts: BillInvoiceSource,
    private val configManager: IShopConfigurationManager,
    private val allocationWriter: AllocationWriter,
    private val dbErrors: DbErrors,
    private val writeLock: WriteLock,
    private val invoices: SalesInvoiceRecordRepository,
    private val debtors: DebtorRepository,
    private val shops: ShopInfoRepository,
    private val documents: DocumentRecordRepository,
    private val tx: Transactor,
    private val archiver: SalesInvoiceArchiver,
    private val auditor: OperationAuditor,
    private val terminals: TerminalRepository,
    private val employees: EmployeeRepository,
    private val clearingBills: ClearingBillWriter,
) : SalesInvoiceService {
    override suspend fun createFromBillAsDto(
        request: SalesInvoiceDto.CreateFromBillRequestDto,
        createdBy: UUID?,
    ): SalesInvoiceDto.ResponseDto = getAsDto(createDraftFromBill(request.billId, request.toBuyer()).id)

    override suspend fun issueAsDto(
        invoiceId: Long,
        issuedBy: UUID,
    ): SalesInvoiceDto.ResponseDto {
        issue(invoiceId, issuedBy)
        return getAsDto(invoiceId)
    }

    override suspend fun cancelAsDto(
        invoiceId: Long,
        cancelledBy: UUID,
        reason: String?,
    ): SalesInvoiceDto.ResponseDto {
        val storno = cancel(invoiceId, cancelledBy, reason)
        return getAsDto(storno.id)
    }

    override suspend fun listAsDto(
        status: String?,
        invoiceTypeCode: String?,
        open: Boolean,
        overdue: Boolean,
        debtorId: Long?,
        limit: Int,
        offset: Long,
    ): SalesInvoiceDto.ListResponseDto {
        val filter = listFilter(status, invoiceTypeCode, open, overdue, debtorId)
        return tx.run {
            val page = invoices.list(filter, limit = limit.coerceIn(1, 200), offset = offset.coerceAtLeast(0L))
            SalesInvoiceDto.ListResponseDto(items = page.map { it.toListItemDto() }, total = invoices.count(filter))
        }
    }

    /**
     * The list filter. `overdue` implies `open`: an overdue filter over drafts or cancellations is meaningless —
     * only an issued row with a positive residual can be late — so a caller asking for overdue rows gets the open
     * bucket narrowed, never the whole table with the flag dropped. Overdue = the due day is over
     * ([OverdueCutoff]: `due_date < start of today`).
     */
    private fun listFilter(
        status: String?,
        invoiceTypeCode: String?,
        open: Boolean,
        overdue: Boolean,
        debtorId: Long?,
    ): SalesInvoiceListFilter {
        val parsedStatus =
            status?.takeIf { it.isNotBlank() }?.let {
                runCatching { SalesInvoiceStatus.valueOf(it.uppercase()) }.getOrElse { _ ->
                    throw PosException(
                        PosErrorCode.VALIDATION_FAILED,
                        HttpStatusCode.BadRequest,
                        "Unknown status '$it'",
                    )
                }
            }
        return SalesInvoiceListFilter(
            status = parsedStatus?.name,
            invoiceTypeCode = invoiceTypeCode?.takeIf { it.isNotBlank() },
            open = open || overdue,
            overdueBefore = if (overdue) OverdueCutoff.of(currentTimeStamp()) else null,
            debtorId = debtorId,
        )
    }

    override suspend fun getAsDto(invoiceId: Long): SalesInvoiceDto.ResponseDto =
        tx.run { (invoices.loadAggregate(invoiceId) ?: throw notFound(invoiceId)).toDto() }

    override suspend fun createStandaloneAsDto(
        request: SalesInvoiceDto.CreateStandaloneRequestDto,
        createdBy: UUID?,
    ): SalesInvoiceDto.ResponseDto =
        tx.run(write = true) {
            val shop = shops.first() ?: throw NoSuchElementException("No shop_info row to issue the invoice from")
            val debtor = request.debtorId?.let(debtors::findById)
            requireActiveDebtor(debtor)
            val mapped = StandaloneInvoiceMapper.toContent(request.lines)
            val created = invoices.createDraft(standaloneDraft(request, shop.shopId, shop.toInvoiceSeller(), debtor?.id, mapped))
            invoices.upsertBooking(created.id, request.revenueAccountNo, request.buCode)
            checkNotNull(invoices.loadAggregate(created.id)).toDto()
        }

    /** The new STANDALONE draft: the typed buyer (trimmed, blank as NULL), the seller snapshot and the derived lines. */
    private fun standaloneDraft(
        request: SalesInvoiceDto.CreateStandaloneRequestDto,
        shopId: Long,
        seller: InvoiceSeller,
        debtorId: Long?,
        mapped: MappedLines,
    ) = NewSalesInvoice(
        shopId = shopId,
        revenueOrigin = RevenueOrigin.STANDALONE,
        buyer =
            SalesInvoiceParty(
                name = request.buyerName.trim(),
                vatId = request.buyerVatId.trimmedOrNull(),
                street = request.buyerStreet.trimmedOrNull(),
                zip = request.buyerZip.trimmedOrNull(),
                city = request.buyerCity.trimmedOrNull(),
                country = request.buyerCountry.trimmedOrNull(),
                email = request.buyerEmail.trimmedOrNull(),
            ),
        issueDate = currentTimeStamp(),
        serviceDate = parseDateTime(request.serviceDate),
        debtorId = debtorId,
        seller = seller.toSnapshot(),
        dueDate = request.dueDate?.let { parseDateTime(it) },
        // Derived lines and summed breakdown — no client-supplied total reaches the row.
        totals =
            SalesInvoiceTotals(
                lineNetTotal = mapped.lineNetTotal,
                taxExclusiveTotal = mapped.lineNetTotal,
                taxTotal = mapped.taxTotal,
                taxInclusiveTotal = mapped.taxInclusiveTotal,
            ),
        paymentTermsText = request.paymentTermsText.trimmedOrNull(),
        notes = request.notes.trimmedOrNull(),
        lines =
            mapped.lines.mapIndexed { index, line ->
                NewSalesInvoiceLine(
                    lineNo = index + 1,
                    itemName = line.itemName,
                    itemDescription = line.itemDescription,
                    quantity = line.quantity,
                    unitCode = line.unitCode,
                    netUnitPrice = line.netUnitPrice,
                    lineNetAmount = line.lineNetAmount,
                    vatRate = line.vatRate,
                    vatCategoryCode = line.vatCategoryCode,
                    vatAmount = line.vatAmount,
                    lineGrossAmount = line.lineGrossAmount,
                    grossUnitPrice = line.grossUnitPrice,
                )
            },
        vatRows = mapped.vatRows.map { NewSalesInvoiceVatRow(it.vatCategoryCode, it.vatRatePercent, it.taxableAmount, it.vatAmount) },
    )

    override suspend fun updateStandaloneAsDto(
        invoiceId: Long,
        request: SalesInvoiceDto.UpdateStandaloneRequestDto,
    ): SalesInvoiceDto.ResponseDto =
        tx.run(write = true) {
            val invoice = invoices.findById(invoiceId) ?: throw notFound(invoiceId)
            requireStandaloneOrigin(invoice)
            requireActiveDebtor(invoice.debtorId?.let(debtors::findById))
            val mapped = StandaloneInvoiceMapper.toContent(request.lines)
            val content =
                StandaloneInvoiceContent(
                    buyerName = request.buyerName,
                    buyerVatId = request.buyerVatId,
                    buyerStreet = request.buyerStreet,
                    buyerZip = request.buyerZip,
                    buyerCity = request.buyerCity,
                    buyerCountry = request.buyerCountry,
                    buyerEmail = request.buyerEmail,
                    serviceDate = parseDateTime(request.serviceDate),
                    dueDate = request.dueDate?.let { parseDateTime(it) },
                    paymentTermsText = request.paymentTermsText,
                    notes = request.notes,
                    lines = mapped.lines,
                    vatRows = mapped.vatRows,
                    lineNetTotal = mapped.lineNetTotal,
                    taxTotal = mapped.taxTotal,
                    taxInclusiveTotal = mapped.taxInclusiveTotal,
                )
            if (!invoices.replaceDraftContent(invoiceId, content)) throw immutable(invoice, "edited")
            invoices.upsertBooking(invoiceId, request.revenueAccountNo, request.buCode)
            checkNotNull(invoices.loadAggregate(invoiceId)).toDto()
        }

    override suspend fun deleteStandalone(invoiceId: Long) {
        tx.run(write = true) {
            val invoice = invoices.findById(invoiceId) ?: throw notFound(invoiceId)
            if (!invoices.deleteDraft(invoiceId)) throw immutable(invoice, "deleted")
        }
    }

    /**
     * The draft mutators are compare-and-set on DRAFT; a refusal reads as before (`SALES_INVOICE_IMMUTABLE`, 409),
     * naming the status the caller read.
     */
    private fun immutable(
        invoice: SalesInvoiceRecord,
        attemptedAction: String,
    ) = PosException(
        PosErrorCode.SALES_INVOICE_IMMUTABLE,
        HttpStatusCode.Conflict,
        "Invoice ${invoice.id} is ${invoice.status} and cannot be $attemptedAction. " +
            "An issued invoice changes only through a 381 Gutschrift.",
    )

    /**
     * The standalone editor is only for case-C invoices. A `POS_SETTLED` draft is a snapshot of a
     * fiscalised bill — its lines, VAT split and totals are the receipt's — and rewriting them with
     * typed ones would issue a §14 document for an arbitrary amount carrying the TSE signature of a
     * receipt for a different amount. `replaceDraftContent` guards only on status, so this is the
     * origin check that keeps the bill snapshot intact.
     */
    override suspend fun settleAtTill(
        invoiceId: Long,
        request: SalesInvoiceDto.SettleAtTillRequestDto,
        employeeId: UUID,
        deviceId: String,
    ): SalesInvoiceDto.ResponseDto {
        request.validate().let { errors ->
            if (errors.isNotEmpty()) {
                throw PosException(
                    PosErrorCode.VALIDATION_FAILED,
                    HttpStatusCode.BadRequest,
                    errors.joinToString("; "),
                )
            }
        }

        // Suspend config reads, hoisted out of the transaction exactly as BillServiceImpl.createBill does. The signing
        // reads the TSE mode and failure behaviour again itself (BillSigner's one-argument attempt).
        val mode = configManager.getTseMode()
        val defaultCurrency = configManager.getDefaultCurrency()

        // Phase 1: the clearing bill, its payment and the allocation, written together or not at all.
        // Under READ_COMMITTED the bill-number counter row serialises without a serialization
        // failure; the translation is the last line of defence that keeps a numbering conflict a 409.
        var reserved: String? = null
        val signing =
            try {
                tx.run(write = true) {
                    // First statement: the ledger key, before the open-amount read below and before the bill-number
                    // month row, so the lock order stays ALLOCATION_LEDGER -> ecr's numbering locks.
                    writeLock.lock(AccountingLocks.ALLOCATION_LEDGER)
                    val invoice = invoices.findById(invoiceId) ?: throw notFound(invoiceId)

                    if (invoice.status != SalesInvoiceStatus.ISSUED) {
                        throw PosException(
                            PosErrorCode.SALES_INVOICE_NOT_ISSUABLE,
                            HttpStatusCode.Conflict,
                            "Only an ISSUED invoice can be settled at the till; this one is ${invoice.status}",
                        )
                    }
                    if (invoice.revenueOrigin != RevenueOrigin.POS_RECEIVABLE) {
                        throw PosException(
                            PosErrorCode.SALES_INVOICE_ORIGIN_MISMATCH,
                            HttpStatusCode.Conflict,
                            "Only a till-opened receivable can be cleared at the till; this invoice is " +
                                "${invoice.revenueOrigin}. A bank transfer clears through the bank route, not the till.",
                        )
                    }
                    val original =
                        clearingBills.originalOf(invoice.billId)
                            ?: throw PosException(
                                PosErrorCode.SALES_INVOICE_ORIGIN_MISMATCH,
                                HttpStatusCode.Conflict,
                                "Receivable invoice $invoiceId has no originating bill to supply a table session",
                            )

                    clearingBills.requireSettlingTender(request.paymentTypeId)

                    val amount = BigDecimal(request.amount)
                    val openAmount = invoice.totals.openAmount
                    if (amount > openAmount) {
                        throw PosException(
                            PosErrorCode.SALES_INVOICE_OVERPAYMENT,
                            HttpStatusCode.Conflict,
                            "Amount $amount exceeds the open receivable of $openAmount",
                        )
                    }

                    // Terminal + fiscal-signing guard fail-fast, before any row is written.
                    val terminal = requireSigningTerminal(terminals, deviceId, mode)

                    val employee =
                        employees.getEmployeeById(employeeId)
                            ?: throw PosException(
                                PosErrorCode.EMPLOYEE_NOT_FOUND,
                                HttpStatusCode.NotFound,
                                "Employee not found: $employeeId",
                            )

                    val now = currentTimeStamp()
                    val billNumber = clearingBills.reserveNumber().also { reserved = it }
                    val clearingBillId =
                        clearingBills.write(
                            ClearingBill(
                                invoiceId = invoiceId,
                                billNumber = billNumber,
                                employeeId = employee.id,
                                original = original,
                                terminalId = terminal.id,
                                paymentTypeId = request.paymentTypeId,
                                amount = amount,
                                currency = defaultCurrency,
                                at = now,
                            ),
                        )

                    // Drop open_amount through the writer so recomputeSalesInvoice owns the residual.
                    allocationWriter.allocate(
                        NewAllocation(
                            sourceKind = AllocationSourceKind.TILL_RECEIPT,
                            targetKind = AllocationTargetKind.SALES_INVOICE,
                            amount = amount,
                            matchedBy = AllocationMatchedBy.MANUAL,
                            billId = clearingBillId,
                            salesInvoiceId = invoiceId,
                        ),
                    )

                    ClearingBillSigning(
                        billId = clearingBillId,
                        billNumber = billNumber,
                        processData = clearingBills.processDataOf(clearingBillId),
                        clientId = terminal.clientId,
                    )
                }
            } catch (e: Exception) {
                throw clearingBills.conflictOrNull(e) ?: e
            } finally {
                // The transaction has ended, committed or not; the reservation may be released.
                reserved?.let(clearingBills::release)
            }

        // Phase 2: TSE signing through ecr's BillSigner, outside any transaction; the outcome is recorded in its own
        // transaction under NonCancellable. A FAIL-mode failure still leaves the committed clearing bill behind,
        // marked FAILED, for the pending sweeper.
        clearingBills.sign(signing)

        return getAsDto(invoiceId)
    }

    /**
     * A deactivated debtor takes no new invoice — created, edited or issued. The adminApp picker
     * already lists active debtors only, and the editor withholds Speichern/Ausstellen for a draft
     * whose debtor went inactive; this is the server half of that guard, so a direct API call cannot
     * go around it. Deleting such a draft stays possible: that is the way out.
     */
    private fun requireActiveDebtor(debtor: DebtorRecord?) {
        if (debtor == null || debtor.isActive) return
        throw PosException(
            PosErrorCode.DEBTOR_INACTIVE,
            HttpStatusCode.Conflict,
            "Debtor ${debtor.displayLabel()} is deactivated and cannot be invoiced; reactivate it first",
        )
    }

    /**
     * How a refusal names the debtor. The Debitorennummer is optional, and the message used to read
     * "Debtor null is deactivated" for a debtor without one; the partner's name is always present.
     */
    private fun DebtorRecord.displayLabel(): String {
        val name = party.name.trim().ifBlank { "#$id" }
        val number = debtorNo?.trim()?.takeIf { it.isNotEmpty() } ?: return "'$name'"
        return "$number '$name'"
    }

    private fun requireStandaloneOrigin(invoice: SalesInvoiceRecord) {
        if (invoice.revenueOrigin != RevenueOrigin.STANDALONE) {
            throw PosException(
                PosErrorCode.SALES_INVOICE_ORIGIN_MISMATCH,
                HttpStatusCode.Conflict,
                "Invoice ${invoice.id} has revenue origin ${invoice.revenueOrigin.name} and " +
                    "cannot be edited through the standalone editor; only STANDALONE invoices can.",
            )
        }
    }

    private fun String?.trimmedOrNull(): String? = this?.trim()?.ifBlank { null }

    private fun parseDateTime(raw: String): kotlinx.datetime.LocalDateTime =
        runCatching { kotlinx.datetime.LocalDateTime.parse(raw) }.getOrElse {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.BadRequest,
                "Invalid date-time '$raw' — expected ISO-8601 local date-time",
            )
        }

    private fun SalesInvoiceDto.CreateFromBillRequestDto.toBuyer() =
        InvoiceBuyer(
            name = buyerName,
            vatId = buyerVatId,
            street = buyerStreet,
            zip = buyerZip,
            city = buyerCity,
            country = buyerCountry,
            email = buyerEmail,
        )

    /**
     * Serves the file archived at issue. Reads bytes; renders nothing.
     */
    override suspend fun reprint(invoiceId: Long): ByteArray {
        val storagePath = configManager.getDocumentStoragePath()
        val relativePath =
            tx.run {
                val invoice = invoices.findById(invoiceId) ?: throw notFound(invoiceId)
                val documentId =
                    invoice.documentId
                        ?: throw PosException(
                            PosErrorCode.SALES_INVOICE_NOT_ISSUABLE,
                            HttpStatusCode.NotFound,
                            "Invoice $invoiceId has no archived document; only an issued invoice has one",
                        )
                documents.findById(documentId)?.filePath
                    ?: throw PosException(
                        PosErrorCode.SALES_INVOICE_NOT_ISSUABLE,
                        HttpStatusCode.NotFound,
                        "Invoice $invoiceId references document $documentId, which does not exist",
                    )
            }

        val file = File(FileStorageHelper.resolveStoredPath(relativePath, storagePath))
        if (!file.exists()) {
            // Not a 404: the row says we issued this document and are required to keep it ten years
            // (§147 AO). A missing file is a retention incident and must read as one.
            throw PosException(
                PosErrorCode.SALES_INVOICE_NOT_ISSUABLE,
                HttpStatusCode.InternalServerError,
                "The archived PDF for invoice $invoiceId is missing from storage at ${file.path}",
            )
        }
        return withContext(Dispatchers.IO) { file.readBytes() }
    }

    override suspend fun createFromBill(
        billId: Long,
        buyer: InvoiceBuyer,
        createdBy: UUID?,
    ): SalesInvoiceRecord = createDraftFromBill(billId, buyer)

    /**
     * Writes a from-bill draft. A second live invoice raced past the `hasLiveInvoice` guard violates
     * `sales_invoice_one_live_per_bill` (the insert's transaction is rolled back) and is refused with the guard's
     * own 409, not a 500.
     */
    private suspend fun createDraftFromBill(
        billId: Long,
        buyer: InvoiceBuyer,
    ): SalesInvoiceRecord =
        try {
            tx.run(write = true) { writeDraftFromBill(billId, buyer) }
        } catch (e: Exception) {
            if (e !is PosException && dbErrors.violates(e, ONE_LIVE_PER_BILL_KEY)) throw alreadyInvoiced(billId)
            throw e
        }

    private fun alreadyInvoiced(billId: Long) =
        PosException(
            PosErrorCode.SALES_INVOICE_BILL_ALREADY_INVOICED,
            HttpStatusCode.Conflict,
            "Bill $billId already has a live invoice. Cancel it before issuing another.",
        )

    private fun writeDraftFromBill(
        billId: Long,
        buyer: InvoiceBuyer,
    ): SalesInvoiceRecord {
        val facts =
            billFacts.gather(billId)?.copy(receivableTender = receivableTenderOf(billId))
                ?: throw PosException(
                    PosErrorCode.SALES_INVOICE_BILL_NOT_INVOICEABLE,
                    HttpStatusCode.NotFound,
                    "Bill $billId not found",
                )

        // Only a standing sale may be invoiced — refused before the mapper, whose "no items"
        // refusal would otherwise answer a Storno Beleg with a less precise reason.
        BillInvoiceabilityGuard.requireStandingSale(facts.billId, facts.kind, facts.isCancelled)

        // The mapper checks the bill agrees with itself; the guard checks it may be invoiced at
        // all. Both run before a row is written, so a refusal leaves nothing behind.
        val content = BillToInvoiceMapper.toDraftContent(facts, buyer)
        BillInvoiceabilityGuard.requireInvoiceable(
            BillInvoiceabilityFacts(
                billId = facts.billId,
                kind = facts.kind,
                isCancelled = facts.isCancelled,
                isTraining = facts.isTraining,
                billAmount = facts.billAmount,
                promotionAmount = facts.promotionAmount,
                vatDetailTotal = facts.vatRows.fold(BigDecimal.ZERO) { acc, row -> acc + row.totalAmount },
                ownerTip = facts.ownerTip,
                hasLiveInvoice = facts.hasLiveInvoice,
                receivableTender = facts.receivableTender,
            ),
            invoiceGross = content.taxInclusiveTotal,
        )

        val shop = shops.first() ?: throw NoSuchElementException("No shop_info row to issue the invoice from")
        return invoices.createDraft(fromBillDraft(content, shop.shopId))
    }

    private fun fromBillDraft(
        content: DraftInvoiceContent,
        shopId: Long,
    ) = NewSalesInvoice(
        shopId = shopId,
        // Case A or case B is decided by how the bill was SETTLED, not by the invoice: any
        // completed payment leg frozen as receivable makes this a POS_RECEIVABLE (slice 4c).
        // Re-derived at issue too, from the bill as it stands then.
        revenueOrigin = originFor(content.billId),
        billId = content.billId,
        buyer =
            SalesInvoiceParty(
                name = content.buyer.name,
                vatId = content.buyer.vatId,
                street = content.buyer.street,
                zip = content.buyer.zip,
                city = content.buyer.city,
                country = content.buyer.country,
                email = content.buyer.email,
            ),
        seller = content.seller.toSnapshot(),
        issueDate = currentTimeStamp(),
        serviceDate = content.serviceDate,
        totals =
            SalesInvoiceTotals(
                lineNetTotal = content.lineNetTotal,
                allowanceTotal = content.allowanceTotal,
                taxExclusiveTotal = content.taxExclusiveTotal,
                taxTotal = content.taxTotal,
                taxInclusiveTotal = content.taxInclusiveTotal,
            ),
        notes = content.paymentNote,
        tse = content.tse?.let { tseSnapshot(content.billId, it) } ?: SalesInvoiceTseSnapshot(),
        lines =
            content.lines.map { line ->
                NewSalesInvoiceLine(
                    lineNo = line.lineNo,
                    itemName = line.itemName,
                    quantity = line.quantity,
                    unitCode = "C62",
                    netUnitPrice = line.netUnitPrice,
                    lineNetAmount = line.netAmount,
                    vatRate = line.vatRatePercent,
                    vatCategoryCode = vatCategoryFor(line.vatRatePercent),
                    vatAmount = line.vatAmount,
                    lineGrossAmount = line.grossAmount,
                    // A bill line is one unit at its gross price — there is no sub-cent unit to lose.
                    grossUnitPrice = line.grossAmount,
                    sourceOrderItemId = line.sourceOrderItemId,
                )
            },
        vatRows =
            content.vatRows.map { row ->
                NewSalesInvoiceVatRow(vatCategoryFor(row.vatRatePercent), row.vatRatePercent, row.taxableAmount, row.vatAmount)
            },
        allowances =
            content.allowances.mapIndexed { index, allowance ->
                NewSalesInvoiceAllowance(
                    position = index + 1,
                    isCharge = false,
                    amount = allowance.amount,
                    vatCategoryCode = vatCategoryFor(allowance.vatRatePercent),
                    vatRate = allowance.vatRatePercent,
                    vatAmount = allowance.vatAmount,
                    grossAmount = allowance.grossAmount,
                    reasonText = allowance.reason,
                    reasonCode = allowance.reasonCode,
                    billPromotionId = allowance.billPromotionId,
                )
            },
    )

    /**
     * The bill's signature block, frozen on the draft. The ClientID has no column of its own; the payload freezes
     * it, and is written only for a NORMAL-mode signature (toTseQrCodeContent's guard) — see toTseReceiptData.
     */
    private fun tseSnapshot(
        billId: Long,
        tse: DraftTseBlock,
    ) = SalesInvoiceTseSnapshot(
        serialNumber = tse.serialNumber,
        transactionNumber = tse.transactionNumber,
        signatureCounter = tse.signatureCounter,
        signature = tse.signature,
        signatureAlgorithm = tse.signatureAlgorithm,
        logTimeFormat = tse.logTimeFormat,
        processType = tse.processType,
        startTime = tse.startTime,
        endTime = tse.endTime,
        timestamp = tse.timestamp,
        startTimestamp = tse.startTimestamp,
        qrCodePayload = qrPayloadOfBill(billId, tse.transactionNumber),
    )

    /** Snapshotted at creation, not read live at issue: `shop_info` is editable and an issued invoice is not. */
    private fun InvoiceSeller.toSnapshot() =
        SalesInvoiceSellerSnapshot(
            name = name,
            vatId = vatId,
            taxNumber = taxNumber,
            street = street,
            zip = zip,
            city = city,
            country = country,
        )

    /**
     * The Anhang I payload of [billId]'s TSE transaction, or null — when the bill is unsigned, was
     * signed in SIMULATION mode, or its transaction is not the one with [expectedTanr] (the snapshot
     * must describe a single signature, never two).
     */
    private fun qrPayloadOfBill(
        billId: Long,
        expectedTanr: Long?,
    ): String? = billFacts.tseQrPayload(billId, expectedTanr)

    /**
     * A draft created before the payload was snapshotted has the structured TSE columns but no
     * payload, and would therefore print the Ausfall line. Fill it at issue from the same bill
     * transaction — guarded by the TANR, so it can only ever complete the snapshot it belongs to.
     */
    private fun backfilledQrPayload(invoice: SalesInvoiceRecord): String? {
        val current = invoice.tse.qrCodePayload
        if (current != null) return current
        val billId = invoice.billId ?: return null
        val tanr = invoice.tse.transactionNumber ?: return null
        return qrPayloadOfBill(billId, tanr)
    }

    /**
     * `Z` for a zero rate, `S` otherwise — what a German restaurant issues. `AE`/`K` (reverse
     * charge, intra-community) belong to the standalone invoices of slice 4b, where a human picks
     * them.
     */
    private fun vatCategoryFor(ratePercent: java.math.BigDecimal): String = if (ratePercent.signum() == 0) "Z" else "S"

    /**
     * Issues a draft in **one** write transaction ([issueInTransaction]): validate, draw the §14 number, freeze, render
     * and archive. The suspend reads (numbering config, storage root) run before it; the render and the archive run
     * inside it as blocking calls, so the number, the `ISSUED` state and the archived document commit or roll back
     * together — a failed render, storage write or any later exception returns the number and leaves no `ISSUED`
     * invoice without its document. Returns the issued invoice, read after commit.
     */
    override suspend fun issue(
        invoiceId: Long,
        issuedBy: UUID,
    ): SalesInvoiceRecord {
        val config = numberingConfig()
        val storageRoot = configManager.getDocumentStoragePath()
        numberingConflictsAs409 { tx.run(write = true) { issueInTransaction(invoiceId, issuedBy, config, storageRoot) } }
        return recordOf(invoiceId)
    }

    private fun issueInTransaction(
        invoiceId: Long,
        issuedBy: UUID,
        config: ArNumberingConfigDto,
        storageRoot: String,
    ) {
        val aggregate = invoices.loadAggregate(invoiceId) ?: throw notFound(invoiceId)
        val invoice = aggregate.header

        // 1. Validate — before anything is consumed.
        SalesInvoiceValidator.requireIssuable(aggregate.toContent())
        // A draft created while its debtor was active must not be issued after the debtor was
        // retired: the check sits here too, before the number, so a refusal leaves no gap.
        requireActiveDebtor(aggregate.debtor)

        // 1a. A debtor who opted into ZUGFeRD is promised a machine-readable e-invoice. If the
        //     invoice is not a valid EN 16931 document we refuse the issue rather than silently
        //     shipping a plain PDF — and we do it BEFORE the number is consumed, so a blocked
        //     issue leaves no gap in the §14 sequence.
        val wantsZugferd = aggregate.debtor?.einvoiceFormat == EInvoiceFormatPreference.ZUGFERD
        if (wantsZugferd) {
            SalesInvoiceEInvoiceRules.validate(aggregate)?.let { problem ->
                throw PosException(
                    PosErrorCode.SALES_INVOICE_EINVOICE_INVALID,
                    HttpStatusCode.UnprocessableEntity,
                    "e-invoice invalid: $problem",
                )
            }
        }

        // 1b. A bill-derived invoice must still agree with its bill (see requireStillInvoiceable).
        requireStillInvoiceable(invoice)

        // 2. Consume the number, inside this transaction so a later failure returns it.
        val number =
            numbers.nextNumber(
                prefix = config.prefix,
                year = invoice.issueDate.year,
                startAt = config.startValue,
                padding = config.padding,
            )

        // 3. Freeze — compare-and-set on DRAFT. A second issue of the same draft that read DRAFT before the first
        //    committed waited on the number row above; it finds the row ISSUED here, is refused, and rolls back the
        //    number it drew (no §14 gap, no second archive).
        if (!invoices.markIssued(invoice.id, number, issuedBy)) throw immutable(invoices.findById(invoice.id) ?: invoice, "issued")

        // 3a. Settle the money fields, rewrite the bill note, and record the number as the Verwendungszweck — the
        //     anchor the AR matcher matches on.
        invoices.applyIssueSettlement(invoice.id, issueSettlementOf(invoice, number))

        // 3b. A STANDALONE invoice records its booking decisions by issue at the latest; 4d
        //     resolves the Personenkonto and posts. POS_SETTLED never posts to AR and gets no row.
        if (invoice.revenueOrigin == RevenueOrigin.STANDALONE && aggregate.booking == null) {
            invoices.insertBooking(
                invoiceId = invoice.id,
                revenueAccountNo = aggregate.debtor?.defaultRevenueAccountNo.trimmedOrNull(),
                buCode = aggregate.debtor?.defaultBuCode.trimmedOrNull(),
            )
        }

        // 4. Archive the PDF, inside this transaction: an invoice that is issued without its
        //    document is the gap this slice exists to close. A ZUGFeRD debtor gets the hybrid
        //    PDF/A-3 (validated in step 1a); everyone else gets the plain PDF, unchanged.
        val issued = checkNotNull(invoices.loadAggregate(invoice.id)) { "Issued invoice ${invoice.id} not found" }
        val pdfData = issued.toPdfData(number)
        val bytes =
            if (wantsZugferd) {
                renderSalesInvoiceZugferdPdf(pdfData, SalesInvoiceEInvoiceRules.ciiXml(issued))
            } else {
                renderSalesInvoicePdf(pdfData)
            }
        val document = archiver.archive(bytes, identifier = number, employeeId = issuedBy, storageRoot = storageRoot)
        invoices.linkDocument(invoice.id, document.id)
    }

    /**
     * A bill-derived invoice must still agree with its bill. The guard runs on the CREATE path too, but it is
     * re-asserted at issue because `replaceDraftContent` is status-guarded only: any future editor that could touch
     * a POS_SETTLED draft would otherwise issue a §14 document for an arbitrary amount carrying the TSE signature
     * block of a receipt for a different amount. Re-running the guard before the number is consumed keeps a rejected
     * issuance free of gaps. Every bill-derived origin, not only POS_SETTLED: a POS_RECEIVABLE draft renders a bill
     * just the same, and the bill must still be a standing sale when it is issued.
     */
    private fun requireStillInvoiceable(invoice: SalesInvoiceRecord) {
        if (invoice.revenueOrigin == RevenueOrigin.STANDALONE) return
        val billId = invoice.billId ?: return
        val facts =
            billFacts.gather(billId)
                ?: throw PosException(
                    PosErrorCode.SALES_INVOICE_BILL_NOT_INVOICEABLE,
                    HttpStatusCode.Conflict,
                    "Bill $billId no longer exists; invoice ${invoice.id} cannot be issued",
                )
        BillInvoiceabilityGuard.requireInvoiceable(
            BillInvoiceabilityFacts(
                billId = facts.billId,
                kind = facts.kind,
                isCancelled = facts.isCancelled,
                isTraining = facts.isTraining,
                billAmount = facts.billAmount,
                promotionAmount = facts.promotionAmount,
                vatDetailTotal = facts.vatRows.fold(BigDecimal.ZERO) { acc, row -> acc + row.totalAmount },
                ownerTip = facts.ownerTip,
                // At issue the invoice being issued is itself a non-cancelled row for this bill, so the
                // gatherer's live-invoice flag would refuse it as "already invoiced". Exclude self: the
                // only question here is whether some OTHER live invoice exists.
                hasLiveInvoice = invoices.hasLiveInvoiceForBill(billId, excludingInvoiceId = invoice.id),
                receivableTender = receivableTenderOf(billId),
            ),
            invoiceGross = invoice.totals.taxInclusiveTotal ?: BigDecimal.ZERO,
        )
    }

    /** The invoice as the interface returns it, read after the write transaction committed. */
    private suspend fun recordOf(invoiceId: Long): SalesInvoiceRecord = tx.run { checkNotNull(invoices.findById(invoiceId)) }

    /**
     * Runs a transaction that draws a §14 number, reporting a lost numbering race as 409
     * `SALES_INVOICE_NUMBER_COLLISION` rather than a 500 ([ArNumberConflict], through the engine's [dbErrors]). The
     * transaction rolled back, so the number was not consumed.
     */
    private suspend fun <T> numberingConflictsAs409(block: suspend () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            throw ArNumberConflict.toConflictOrNull(e, dbErrors) ?: e
        }

    /**
     * Cancels an issued invoice with a 381 Gutschrift in **one** write transaction ([cancelInTransaction]), audited as
     * `CANCEL_SALES_INVOICE`. The suspend reads run before it; the Gutschrift's render and archive run inside it, so
     * the cancellation, the Gutschrift's number and its archived document commit or roll back together.
     */
    override suspend fun cancel(
        invoiceId: Long,
        cancelledBy: UUID,
        reason: String?,
    ): SalesInvoiceRecord {
        // FO-65: the reason is printed on the Gutschrift, so it is mandatory and bounded like the
        // incoming-invoice cancellation's. The check runs BEFORE the audited block on purpose: a
        // malformed request is refused with 400 before anything is consumed and leaves no audit row
        // (unlike a refusal of the invoice's state, which is audited below).
        val validReason = validatedCancelReason(reason)
        val config = numberingConfig()
        // T9-12: a cancellation is a § 14 correction of an issued invoice, so it leaves an audit
        // row — on success and on refusal alike. The entity is the ORIGINAL invoice, the one acted on.
        val (stornoId, _) =
            auditor.audited(
                AuditSpec<Pair<Long, String>>(
                    context = "cancelSalesInvoice(invoiceId=$invoiceId, cancelledBy=$cancelledBy)",
                    employeeId = cancelledBy.toString(),
                    operation = "CANCEL_SALES_INVOICE",
                    entityType = "SALES_INVOICE",
                    auditEntity = { AuditEntityRef(id = invoiceId.toString(), name = "Sales invoice $invoiceId cancelled") },
                    // A refusal names the invoice too, not the "FAILED" placeholder: the attempt belongs in
                    // that invoice's trail.
                    failedEntityId = invoiceId.toString(),
                    // The success row names the Gutschrift exactly as the entity's toString() did before the
                    // cancellation moved to records; the audit-log screen shows this text.
                    auditState = { (stornoId, number) -> "SalesInvoice(id=$stornoId, number=$number, status=ISSUED)" },
                ),
            ) {
                // Read inside the audited block (a failing read is audited, as before) but before the transaction:
                // a suspend read cannot run inside tx.run.
                val storageRoot = configManager.getDocumentStoragePath()
                numberingConflictsAs409 {
                    tx.run(write = true) { cancelInTransaction(invoiceId, cancelledBy, validReason, config, storageRoot) }
                }
            }
        return recordOf(stornoId)
    }

    private fun validatedCancelReason(reason: String?): String {
        if (!SalesInvoiceDto.CancelRequestDto.isValidReason(reason)) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.BadRequest,
                "reason is required and must be at most ${SalesInvoiceDto.CancelRequestDto.MAX_REASON_LENGTH} characters",
            )
        }
        return reason!!.trim()
    }

    /** Returns the Gutschrift's id and its §14 number. */
    private fun cancelInTransaction(
        invoiceId: Long,
        cancelledBy: UUID,
        reason: String,
        config: ArNumberingConfigDto,
        storageRoot: String,
    ): Pair<Long, String> {
        // First statement: the ledger key, so no allocation onto the original can pass its ISSUED check while this
        // cancellation commits, and before the AR number row (lock order ALLOCATION_LEDGER -> AR number row).
        writeLock.lock(AccountingLocks.ALLOCATION_LEDGER)
        val original = invoices.loadAggregate(invoiceId) ?: throw notFound(invoiceId)

        // The original must be cancellable before the Gutschrift takes a number. Compare-and-set on ISSUED, so a
        // status that changed since the read refuses here too.
        if (original.header.status != SalesInvoiceStatus.ISSUED ||
            !invoices.markCancelled(invoiceId, cancelledBy, reason)
        ) {
            throw notCancellable(invoices.findById(invoiceId) ?: original.header)
        }
        invoices.setOpenAmount(invoiceId, BigDecimal.ZERO)

        val storno = invoices.createDraft(original.creditNote(reason))
        val number =
            numbers.nextNumber(
                prefix = config.prefix,
                year = storno.issueDate.year,
                startAt = config.startValue,
                padding = config.padding,
            )
        check(invoices.markIssued(storno.id, number, cancelledBy)) { "Gutschrift ${storno.id} was written as a draft in this transaction" }

        // The Gutschrift is itself an issued §14 document, so it is archived like one. Without
        // this an ISSUED invoice could exist with no file, which is the hole this slice closes.
        val issued = checkNotNull(invoices.loadAggregate(storno.id)) { "Gutschrift ${storno.id} not found" }
        val document =
            archiver.archive(renderSalesInvoicePdf(issued.toPdfData(number)), identifier = number, employeeId = cancelledBy, storageRoot = storageRoot)
        invoices.linkDocument(storno.id, document.id)
        return storno.id to number
    }

    private fun notCancellable(invoice: SalesInvoiceRecord) =
        PosException(
            PosErrorCode.SALES_INVOICE_NOT_CANCELLABLE,
            HttpStatusCode.Conflict,
            "Only an ISSUED invoice can be cancelled; invoice ${invoice.id} is ${invoice.status}",
        )

    /**
     * The 381 Gutschrift of this invoice, as a new draft: the same buyer and the ORIGINAL's seller snapshot (§ 14
     * Abs. 4 Nr. 1–2 UStG: the credit note names the issuer of the document it reverses, even if the shop has since
     * moved or renamed), every amount negated, nothing open, the [reason] as its note.
     *
     * It carries the ORIGINAL's TSE block, verbatim. A credit note of a from-bill invoice inherits its revenue origin,
     * so its PDF expects a TSE disclosure; without the snapshot it printed "nicht verfügbar (Ausfall)" for a sale the
     * TSE had signed — asserting an outage that never happened. The credit note reverses a document, not the till
     * sale: no new TSE transaction exists, and the only signature that belongs to the underlying Geschäftsvorfall is
     * the original bill's. So the credit note prints exactly what the original printed — the same signature block, or
     * (when the original bill really went unsigned) the same Ausfall line — and a STANDALONE original, which has
     * neither, still prints none.
     *
     * The allowances reverse with the lines they reduced — same reason, rate and position, every amount negated,
     * exactly as the lines and the VAT rows.
     */
    private fun SalesInvoiceAggregate.creditNote(reason: String): NewSalesInvoice {
        val original = header
        val totals = original.totals
        return NewSalesInvoice(
            shopId = original.shopId,
            revenueOrigin = original.revenueOrigin,
            buyer = original.buyer,
            issueDate = currentTimeStamp(),
            serviceDate = original.serviceDate,
            invoiceTypeCode = "381",
            debtorId = original.debtorId,
            precedingSalesInvoiceId = original.id,
            seller = original.seller,
            currency = original.currency,
            totals =
                SalesInvoiceTotals(
                    lineNetTotal = totals.lineNetTotal?.negate(),
                    allowanceTotal = totals.allowanceTotal?.negate(),
                    chargeTotal = totals.chargeTotal?.negate(),
                    taxExclusiveTotal = totals.taxExclusiveTotal?.negate(),
                    taxTotal = totals.taxTotal?.negate(),
                    taxInclusiveTotal = totals.taxInclusiveTotal?.negate(),
                    amountDue = totals.amountDue?.negate(),
                    openAmount = BigDecimal.ZERO,
                ),
            notes = reason,
            tse = original.tse,
            lines =
                lines.map { line ->
                    NewSalesInvoiceLine(
                        lineNo = line.lineNo,
                        itemName = line.itemName,
                        quantity = line.quantity,
                        netUnitPrice = line.netUnitPrice,
                        lineNetAmount = line.lineNetAmount.negate(),
                        vatRate = line.vatRate,
                        vatAmount = line.vatAmount.negate(),
                        lineGrossAmount = line.lineGrossAmount.negate(),
                        grossUnitPrice = line.grossUnitPrice,
                        unitCode = line.unitCode,
                        vatCategoryCode = line.vatCategoryCode,
                        itemDescription = line.itemDescription,
                    )
                },
            vatRows =
                vatBreakdown.map { row ->
                    NewSalesInvoiceVatRow(
                        vatCategoryCode = row.vatCategoryCode,
                        vatRate = row.vatRate,
                        taxableAmount = row.taxableAmount.negate(),
                        vatAmount = row.vatAmount.negate(),
                    )
                },
            allowances =
                allowances.sortedBy { it.position }.map { allowance ->
                    NewSalesInvoiceAllowance(
                        position = allowance.position,
                        isCharge = allowance.isCharge,
                        amount = allowance.amount.negate(),
                        vatCategoryCode = allowance.vatCategoryCode,
                        vatRate = allowance.vatRate,
                        vatAmount = allowance.vatAmount.negate(),
                        grossAmount = allowance.grossAmount.negate(),
                        baseAmount = allowance.baseAmount?.negate(),
                        percentage = allowance.percentage,
                        reasonText = allowance.reasonText,
                        reasonCode = allowance.reasonCode,
                        billPromotionId = allowance.billPromotionId,
                    )
                },
        )
    }

    /**
     * The receivable share of a bill: the sum of its completed payment legs frozen as receivable.
     */
    private fun receivableTenderOf(billId: Long): BigDecimal = billFacts.receivableTender(billId)

    /** `POS_RECEIVABLE` when any effective leg is receivable, else `POS_SETTLED`. */
    private fun originFor(billId: Long): RevenueOrigin =
        if (receivableTenderOf(billId).signum() > 0) RevenueOrigin.POS_RECEIVABLE else RevenueOrigin.POS_SETTLED

    /**
     * What issuing writes besides the number.
     *
     * The money split: `POS_SETTLED` is fully prepaid (the till already took the money, so BT-113 equals the total
     * and BT-115 is zero), `STANDALONE` fully open, and `POS_RECEIVABLE` splits by the bill's receivable share — a
     * mixed tender leaves the cash legs prepaid and only the receivable open (spec §7). The origin is re-derived from
     * the bill first, so the invoice describes the settlement the bill has at issue.
     *
     * A from-bill invoice's note says what was received and what is still due. The draft wrote it from the settlement
     * the bill had then; it is rewritten from the final split. From-bill notes are never operator-edited (the
     * standalone editor refuses those drafts), so nothing typed is lost. The [number] is the payment reference, and a
     * bill-derived draft without a QR payload gets it backfilled ([backfilledQrPayload]).
     */
    private fun issueSettlementOf(
        invoice: SalesInvoiceRecord,
        number: String,
    ): SalesInvoiceIssueSettlement {
        val total = invoice.totals.taxInclusiveTotal ?: BigDecimal.ZERO
        val billId = invoice.billId
        val origin = if (billId != null) originFor(billId) else invoice.revenueOrigin
        val split =
            when (origin) {
                RevenueOrigin.POS_SETTLED -> ReceivableSettlement.Split(prepaid = total, due = BigDecimal.ZERO)
                RevenueOrigin.POS_RECEIVABLE -> ReceivableSettlement.split(total, receivableTenderOf(billId ?: 0L))
                RevenueOrigin.STANDALONE -> ReceivableSettlement.Split(prepaid = BigDecimal.ZERO, due = total)
            }
        // The backfill keys on the origin the draft carried, before the re-derivation above.
        val qrPayload = if (invoice.revenueOrigin != RevenueOrigin.STANDALONE) backfilledQrPayload(invoice) else invoice.tse.qrCodePayload
        return SalesInvoiceIssueSettlement(
            revenueOrigin = origin,
            prepaidAmount = split.prepaid,
            amountDue = split.due,
            openAmount = split.due,
            notes = billPaymentNote(invoice, split) ?: invoice.notes,
            paymentReference = number,
            tseQrCodePayload = qrPayload,
        )
    }

    /** The from-bill payment note for [split], or null for a standalone invoice or a bill without a number. */
    private fun billPaymentNote(
        invoice: SalesInvoiceRecord,
        split: ReceivableSettlement.Split,
    ): String? {
        val billId = invoice.billId ?: return null
        val billNumber = billFacts.billNumber(billId) ?: return null
        return BillToInvoiceMapper.paymentNote(paidAt = invoice.serviceDate, billNumber = billNumber, split = split)
    }

    private suspend fun numberingConfig(): ArNumberingConfigDto = ArNumberingPolicy.validated(configManager.getArNumbering())

    private fun SalesInvoiceAggregate.toContent() =
        SalesInvoiceContent(
            buyerName = header.buyer.name,
            hasServiceDate = true,
            lines =
                lines.map {
                    SalesInvoiceLineContent(
                        netAmount = it.lineNetAmount,
                        vatAmount = it.vatAmount,
                        grossAmount = it.lineGrossAmount,
                        vatRate = it.vatRate,
                    )
                },
            vatRows =
                vatBreakdown.map {
                    SalesInvoiceVatContent(
                        vatRate = it.vatRate,
                        taxableAmount = it.taxableAmount,
                        vatAmount = it.vatAmount,
                    )
                },
            taxInclusiveTotal = header.totals.taxInclusiveTotal,
            taxTotal = header.totals.taxTotal,
            allowances =
                allowances.map {
                    SalesInvoiceAllowanceContent(
                        isCharge = it.isCharge,
                        amount = it.amount,
                        vatAmount = it.vatAmount,
                        grossAmount = it.grossAmount,
                        vatRate = it.vatRate,
                    )
                },
            lineNetTotal = header.totals.lineNetTotal,
            allowanceTotal = header.totals.allowanceTotal,
            chargeTotal = header.totals.chargeTotal,
            taxExclusiveTotal = header.totals.taxExclusiveTotal,
        )

    /** Everything the PDF shows, read off the invoice itself — never off the bill. */
    private fun SalesInvoiceAggregate.toPdfData(number: String): SalesInvoicePdfData {
        val invoice = header
        val totals = invoice.totals
        val shop = checkNotNull(shops.findById(invoice.shopId)) { "Shop ${invoice.shopId} of invoice ${invoice.id} not found" }
        return SalesInvoicePdfData(
            invoiceNumber = number,
            issueDate = invoice.issueDate,
            serviceDate = invoice.serviceDate,
            invoiceTypeCode = invoice.invoiceTypeCode,
            precedingInvoiceNumber = preceding?.invoiceNumber,
            buyer =
                InvoiceBuyer(
                    name = invoice.buyer.name,
                    vatId = invoice.buyer.vatId,
                    street = invoice.buyer.street,
                    zip = invoice.buyer.zip,
                    city = invoice.buyer.city,
                    country = invoice.buyer.country,
                    email = invoice.buyer.email,
                ),
            seller =
                InvoiceSeller(
                    name = invoice.seller.name.orEmpty(),
                    vatId = invoice.seller.vatId,
                    taxNumber = invoice.seller.taxNumber,
                    street = invoice.seller.street,
                    zip = invoice.seller.zip,
                    city = invoice.seller.city,
                    country = invoice.seller.country,
                    // Not snapshotted in columns: rendered once, now, and frozen in the archived PDF.
                    // Without them the footer's "Bankverbindung" is empty and the payer is not told
                    // where to pay.
                    phone = shop.shopPhone.nonBlank(),
                    email = shop.shopEmail.nonBlank(),
                    website = shop.shopWebsite.nonBlank(),
                    bankName = shop.shopBankName.nonBlank(),
                    bankIban = shop.shopBankIBAN.nonBlank(),
                    bankBic = shop.shopBankBic.nonBlank(),
                ),
            lines =
                lines.map {
                    SalesInvoicePdfLine(
                        lineNo = it.lineNo,
                        itemName = it.itemName,
                        quantity = it.quantity,
                        netUnitPrice = it.netUnitPrice,
                        grossAmount = it.lineGrossAmount,
                        vatRatePercent = it.vatRate,
                        grossUnitPrice = it.grossUnitPrice,
                    )
                },
            vatRows =
                vatBreakdown.map {
                    SalesInvoicePdfVatRow(
                        vatRatePercent = it.vatRate,
                        taxableAmount = it.taxableAmount,
                        vatAmount = it.vatAmount,
                    )
                },
            allowances =
                allowances.sortedBy { it.position }.map {
                    SalesInvoicePdfAllowance(
                        reason = it.reasonText.orEmpty(),
                        vatRatePercent = it.vatRate,
                        grossAmount = it.grossAmount,
                        isCharge = it.isCharge,
                    )
                },
            // BT-109: the net after allowances. Without one it equals BT-106, so an invoice without a
            // promotion prints exactly what it always did.
            netTotal = totals.taxExclusiveTotal ?: totals.lineNetTotal ?: BigDecimal.ZERO,
            vatTotal = totals.taxTotal ?: BigDecimal.ZERO,
            grossTotal = totals.taxInclusiveTotal ?: BigDecimal.ZERO,
            prepaidAmount = totals.prepaidAmount ?: BigDecimal.ZERO,
            amountDue = totals.amountDue ?: BigDecimal.ZERO,
            paymentNote = invoice.notes,
            paymentReference = invoice.paymentReference,
            dueDate = invoice.dueDate,
            paymentTermsText = invoice.paymentTermsText,
            // A STANDALONE invoice never touched the till, so no TSE applies; only a from-bill
            // invoice (POS_SETTLED/POS_RECEIVABLE) must disclose an absent signature as an Ausfall.
            expectsTse = invoice.revenueOrigin != RevenueOrigin.STANDALONE,
            // The receipt's readable TSE data, from this invoice's own snapshot (AEAO Nr. 2.4.4).
            tse = invoice.toTseReceiptData(),
        )
    }

    private fun String?.nonBlank(): String? = this?.trim()?.ifBlank { null }

    private fun notFound(id: Long) =
        PosException(
            PosErrorCode.SALES_INVOICE_NOT_ISSUABLE,
            HttpStatusCode.NotFound,
            "Sales invoice with id=$id not found",
        )
}
