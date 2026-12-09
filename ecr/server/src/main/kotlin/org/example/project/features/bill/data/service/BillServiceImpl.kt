package org.example.project.features.bill.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.promotion.PromotionDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.employee.isTerminal
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.voucher.VoucherInvalidationSource
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.core.error.PosErrorCode
import org.example.project.core.utils.ItemPromotionCap
import org.example.project.core.utils.RebookTender
import org.example.project.core.utils.isStandingSale
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.features.bill.domain.RebookEligibility
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.models.BillSearchFilter
import org.example.project.features.bill.domain.models.BillSigning
import org.example.project.features.bill.domain.models.BillWriteSettings
import org.example.project.features.bill.domain.models.NewBill
import org.example.project.features.bill.domain.models.NewBillPromotion
import org.example.project.features.bill.domain.models.NewBillVatDetail
import org.example.project.features.bill.domain.models.NewPayment
import org.example.project.features.bill.domain.models.RebookBasis
import org.example.project.features.bill.domain.models.SaleWrite
import org.example.project.features.bill.domain.models.WrittenBill
import org.example.project.features.bill.domain.repository.BillPromotionRepository
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.repository.BillVatDetailRepository
import org.example.project.features.bill.domain.requireMayBillAs
import org.example.project.features.bill.domain.service.BillInvoiceLink
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.bill.mapper.BillRelationLoader
import org.example.project.features.bill.mapper.BillTseParts
import org.example.project.features.bill.mapper.BillView
import org.example.project.features.bill.mapper.BillViews
import org.example.project.features.bill.mapper.forSale
import org.example.project.features.bill.mapper.forStorno
import org.example.project.features.bill.mapper.rebookFacts
import org.example.project.features.bill.mapper.toResponseDto
import org.example.project.features.bill.mapper.toSummaryDto
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.domain.models.ItemExtraRecord
import org.example.project.features.order.domain.models.NewItemExtra
import org.example.project.features.order.domain.models.NewOrderItem
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.payment.domain.models.PaymentTypeRecord
import org.example.project.features.payment.domain.models.VatRecord
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.payment.domain.requireActivePaymentType
import org.example.project.features.printer.domain.service.PrinterService
import org.example.project.features.promotion.domain.models.PromotionRecord
import org.example.project.features.promotion.domain.repository.PromotionRepository
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.features.table.data.service.TableSessionLifecycle
import org.example.project.features.table.domain.models.TableSessionRecord
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.table.mapper.SessionCardRef
import org.example.project.features.table.mapper.TableStatusCards
import org.example.project.features.table.mapper.toCardRef
import org.example.project.features.terminal.domain.models.TerminalRecord
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.terminal.domain.requireSigningTerminal
import org.example.project.features.tse.domain.repository.TseTransactionReader
import org.example.project.features.voucher.domain.models.NewVoucherRedeem
import org.example.project.features.voucher.domain.models.VoucherDebit
import org.example.project.features.voucher.domain.models.VoucherRecord
import org.example.project.features.voucher.domain.service.VoucherLedger
import org.example.project.infrastructure.errors.PosException
import org.example.project.money.Decimal
import org.example.project.utils.OwnerTipApportionment
import org.example.project.utils.OwnerTipBasis
import org.example.project.utils.PromotionGroupApportionment
import org.example.project.utils.PromotionGroupBasis
import org.example.project.utils.TestOnlyApi
import org.example.project.utils.builder.KassenbelegInput
import org.example.project.utils.builder.ProcessDataBuilder
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.formatDecimal
import org.example.project.utils.formatter.toBigDecimal
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.log.AuditEntityRef
import org.example.project.utils.toBigDecimal
import org.example.project.utils.toDecimal
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

/**
 * Implementation of [BillService].
 *
 * [createBill] is [prepareBill] (the shop settings and the month's bill-number seed, before any transaction),
 * [writeSale] (every write, in one REPEATABLE_READ write transaction retried on a serialization failure) and
 * [completeWritten] (the table card and the TSE signing, after the commit). [deleteBill] (the Storno) has the same
 * shape: [prepareBill], its writes in one REPEATABLE_READ write transaction retried on a serialization failure
 * ([stornoInTransaction]), then the card and the signing after the commit. [rebookBill] (the Zahlartwechsel) books the
 * Storno and the Neubuchung ([writeSale]) in one REPEATABLE_READ write transaction, then signs both after the commit,
 * Storno first. A Storno's signing is not cancelled by its caller ([signUncancellable]). Nothing outside the database
 * runs inside a transaction.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Migrated from Result<T, Error> in Stage B Batch 2.
 */
@Suppress("LongParameterList") // the bill's repositories and collaborators
class BillServiceImpl(
    private val bills: BillRepository,
    private val printerService: PrinterService,
    private val saleSigning: SaleSigningGateway,
    private val configManager: IShopConfigurationManager,
    private val invoices: BillInvoiceLink,
    private val voucherLedger: VoucherLedger,
    private val tx: Transactor,
    private val vatDetails: BillVatDetailRepository,
    private val payments: PaymentRepository,
    private val billPromotions: BillPromotionRepository,
    private val orderItems: OrderItemRepository,
    private val sessions: TableSessionRepository,
    private val employees: EmployeeRepository,
    private val views: BillViews,
    private val auditor: OperationAuditor,
    private val numbers: BillNumberAllocator,
    private val signer: BillSigner,
    private val lifecycle: TableSessionLifecycle,
    private val cards: TableStatusCards,
    private val tables: RTableRepository,
    private val terminals: TerminalRepository,
    private val types: PaymentTypeRepository,
    private val vats: VatRepository,
    private val promotions: PromotionRepository,
    private val tse: TseTransactionReader,
) : BillService {
    private val logger = LoggerFactory.getLogger(BillServiceImpl::class.java)

    /** The bill relations, read on [bills] and [orderItems] (`Bill.sq`, `OrderItem.sq`). */
    private val relationLoader = BillRelationLoader(bills, orderItems)

    /**
     * The responses of [records] in their order, relations batch-loaded once ([BillRelationLoader]) and the views
     * once ([BillViews]); the signing note only [withNote] — on a list it would cost one query per row. Runs on the
     * caller's transaction.
     */
    private fun responsesOf(
        records: List<BillRecord>,
        withNote: Boolean,
    ): List<BillDto.BillResponseDto> {
        val relations = relationLoader.load(records.map { it.id }, invoices)
        return views.viewsOf(records).map { view ->
            view.toResponseDto(
                relations = relations.getValue(view.id),
                liveInvoice = invoices.liveInvoiceFor(view.id),
                tse = BillTseParts.of(view, tse),
                note = if (withNote) saleSigning.signingNoteFor(TseEntityType.BILL, view.id.toString()) else null,
            )
        }
    }

    /** A single bill's response plus its Nachsignierung note (single-bill reads and the print path). */
    private fun detailOf(bill: BillRecord): BillDto.BillResponseDto = responsesOf(listOf(bill), withNote = true).single()

    /** Bill [id]'s response plus its Nachsignierung note, or null when there is no such bill. */
    private fun detailOf(id: Long): BillDto.BillResponseDto? = bills.findRecord(id)?.let(::detailOf)

    override suspend fun getAllBills(includeDeleted: Boolean): List<BillDto.BillResponseDto> =
        tx.run { responsesOf(bills.search(BillSearchFilter(includeDeleted = includeDeleted)), withNote = false) }

    override suspend fun getBillById(billId: String): BillDto.BillResponseDto {
        val id = billId.toLong()
        return tx.run { detailOf(id) ?: throw billNotFound(billId) }
    }

    override suspend fun getBillByNumber(billNumber: String): BillDto.BillResponseDto =
        tx.run { detailOf(bills.byNumber(billNumber) ?: throw billNotFoundByNumber(billNumber)) }

    override suspend fun getBillByTseTransactionNumber(transactionNumber: Long): BillDto.BillResponseDto =
        tx.run {
            val bill =
                bills.byTseTransactionNumber(transactionNumber)
                    ?: throw PosException(
                        PosErrorCode.BILL_NOT_FOUND,
                        HttpStatusCode.NotFound,
                        "Bill not found for TSE transaction number $transactionNumber",
                    )
            detailOf(bill)
        }

    override suspend fun getBillsByTableSessionId(
        tableSessionId: Long,
        includeDeleted: Boolean,
    ): List<BillDto.BillResponseDto> =
        tx.run {
            sessions.findById(tableSessionId)
                ?: throw PosException(
                    PosErrorCode.TABLE_HAS_NO_SESSION,
                    HttpStatusCode.NotFound,
                    "TableSession not found: $tableSessionId",
                )
            val all = bills.bySession(tableSessionId)
            responsesOf(if (includeDeleted) all else all.filter { it.deletingReason == null }, withNote = false)
        }

    override suspend fun printBill(
        billId: String,
        employeeId: String,
        bewirtungsbeleg: Boolean,
    ) {
        try {
            // Read before the transaction: the configuration manager suspends.
            if (!configManager.isPrinterSettingsEnabled()) {
                throw PosException(
                    PosErrorCode.PRINTING_DISABLED,
                    HttpStatusCode.Conflict,
                    "Printing is not enabled",
                )
            }
            val employeeUuid = UUID.fromString(employeeId)
            val (detail, printedBy) =
                tx.run {
                    val employee =
                        employees.getEmployeeById(employeeUuid)
                            ?: throw printTargetMissing("Employee $employeeUuid")
                    val billIdLong = billId.toLong()
                    val detail =
                        detailOf(billIdLong)
                            ?: throw printTargetMissing("Bill $billIdLong")
                    if (bewirtungsbeleg) requireBewirtungsbelegable(detail)
                    detail to employee.employeeNumber
                }
            // Printed after the read transaction ended: no printer I/O inside a transaction (the printer service opens
            // its own).
            val result = printerService.printBill(detail, printedBy, bewirtungsbeleg = bewirtungsbeleg)
            if (!result.success) {
                throw PosException(PosErrorCode.PRINTER_UNAVAILABLE, HttpStatusCode.BadGateway, result.message)
            }
        } catch (e: PosException) {
            throw e
        } catch (e: Exception) {
            logger.error("BillServiceImpl.printBill: failed to print billId=$billId", e)
            throw e
        }
    }

    override suspend fun createBill(
        employeeId: String,
        deviceId: String,
        request: BillDto.CreateBillRequestDto,
    ): BillDto.BillResponseDto {
        // The audit wraps the retries, not the other way round: a bill-number conflict that a retry resolves is
        // contention, not a failure, and wrote an ERROR trace plus a FAILED CREATE_BILL row for a bill that exists
        // (real-TSE QA rt14). Only the final outcome is audited.
        val written =
            auditor.audited(createBillAudit(employeeId, deviceId)) {
                BillWriteConflict.retrying(operationName = "createBill(employeeId=$employeeId, tableSessionId=${request.tableSessionId})") {
                    val settings = prepareBill()
                    val reserved = mutableListOf<String>()
                    try {
                        tx.run(write = true, isolation = Isolation.REPEATABLE_READ) {
                            writeSale(saleOf(employeeId, deviceId, request, settings), settings, reserved)
                        }
                    } finally {
                        // After the transaction ended either way: committed, the row holds the number; rolled back,
                        // nothing does (BillNumberTracker).
                        reserved.forEach { BillNumberTracker.release(it) }
                    }
                }
            }
        completeWritten(written)
        // Read after signing on every path: the till renders its receipt dialog — QR code and TSE transaction
        // included — straight from this reply (E2E round 4, R4-2), and a queued bill must already show why.
        return tx.run { detailOf(written.billId) ?: throw billNotFound(written.billId.toString()) }
    }

    /** The CREATE_BILL audit of one sale, naming the bill it wrote: the committed row's own id and Beleg number. */
    private fun createBillAudit(
        employeeId: String,
        deviceId: String,
    ): AuditSpec<WrittenBill> =
        AuditSpec(
            context = "createBill(employeeId=$employeeId)",
            employeeId = employeeId,
            operation = "CREATE_BILL",
            entityType = "BILL",
            deviceId = deviceId,
            auditEntity = { AuditEntityRef(id = it.billId.toString(), name = it.billNumber) },
        )

    /**
     * What a bill write reads before its transaction opens, once per attempt: the shop settings (the configuration
     * manager suspends) and the month's bill-number counter row, seeded in its own READ COMMITTED transaction outside
     * the bill's snapshot ([BillNumberAllocator.ensureSeeded]), so two first bills of a month do not both seed it.
     */
    suspend fun prepareBill(): BillWriteSettings {
        numbers.ensureSeeded()
        return BillWriteSettings(
            tseMode = configManager.getTseMode(),
            allowCrossEmployeeBilling = configManager.isAllowCrossEmployeeBilling(),
            currency = configManager.getDefaultCurrency(),
        )
    }

    /**
     * The sale [request] describes, after the checks that run before anything is written, on the caller's
     * transaction: the terminal and the fiscal-signing guard (fail-fast, so a rejection rolls back nothing), the
     * employee and the station-account refusal (OS-b), the request's own validation, the table and session row locks
     * (TABLE before SESSION, see [writeSale]), the session's state and training flag, and the billing authorisation.
     */
    private fun saleOf(
        employeeId: String,
        deviceId: String,
        request: BillDto.CreateBillRequestDto,
        settings: BillWriteSettings,
    ): SaleWrite {
        // requireSigningTerminal rejects non-terminal (admin-web) clients from fiscal ops and standardizes the
        // not-found code to CARD_TERMINAL_NOT_FOUND (TerminalSigningGuard). See TransactionSigningGuard for the rule.
        val terminal = requireSigningTerminal(terminals, deviceId, settings.tseMode)

        val employee = employees.getEmployeeById(UUID.fromString(employeeId)) ?: throw employeeNotFound(employeeId)
        // No bill under the station account (OS-b). Attribution, not device: a person's own login on the station
        // device bills.
        requireMayBillAs(employee.role)

        try {
            request.validate()
        } catch (e: IllegalArgumentException) {
            throw validationFailed(e.message ?: "Invalid bill request")
        }

        val session = lockedSession(request.tableSessionId)
        if (session.completed) {
            throw PosException(
                PosErrorCode.SESSION_ALREADY_CLOSED,
                HttpStatusCode.Conflict,
                "Cannot create bill: session ${request.tableSessionId} is already completed",
            )
        }
        if (session.isTraining != employee.trainingMode) {
            throw PosException(
                PosErrorCode.TRAINING_MODE_MISMATCH,
                HttpStatusCode.Conflict,
                "Cannot create bill: employee training mode (${employee.trainingMode}) " +
                    "does not match session training mode (${session.isTraining})",
            )
        }

        val authorized =
            session.employeeId == employee.id ||
                employee.isManager() ||
                (settings.allowCrossEmployeeBilling && !employee.role.isTerminal())
        if (!authorized) {
            throw billAuthorizationDenied(
                "Creating Bill for table session ${request.tableSessionId} " +
                    "(table ${session.tableNumber}) is not allowed for employee $employeeId",
            )
        }

        return SaleWrite(
            employee = employee,
            session = session,
            orderItemIds = request.orderItems,
            billAmount = toBigDecimal(request.billAmount),
            tips = toBigDecimal(request.tips),
            payments = request.payments,
            voucherRedeems = request.voucherRedeem,
            promotionRequests = request.promotions,
            terminal = terminal,
        )
    }

    /**
     * Session [sessionId], read after its table's row lock and then its own (TABLE before SESSION, project-wide).
     * Only the session id is known, so the session's table id is read first without a lock: a session's table FK is
     * immutable. Bill completion resets the table row, and order creation resolves the session under the same table
     * row lock and writes it (`touch`), so a bill completing a session and an order attaching new OPEN items to it
     * serialise on the table row; under REPEATABLE_READ the later one fails its lock and is retried on a fresh
     * snapshot.
     */
    private fun lockedSession(sessionId: Long): TableSessionRecord {
        val tableId = (sessions.findById(sessionId) ?: throw sessionNotFound(sessionId)).tableId
        if (!tables.lockRow(tableId)) {
            throw PosException(PosErrorCode.TABLE_NOT_FOUND, HttpStatusCode.NotFound, "Table not found: $tableId")
        }
        if (!sessions.lockRow(sessionId)) throw sessionNotFound(sessionId)
        return sessions.findById(sessionId) ?: throw sessionNotFound(sessionId)
    }

    /**
     * The committed sale's effects outside the database, in this order: its table card (built in the transaction,
     * sent only now, so a rolled-back or retried attempt announces nothing), then its TSE signing ([BillSigner]).
     */
    suspend fun completeWritten(written: WrittenBill) {
        written.card?.let { NotificationService.notifyTableStatusUpdate(it) }
        signer.signOrQueue(written.signing)
    }

    /**
     * Slice 4c §9a — a bill that an outgoing invoice describes cannot be reversed or re-tendered
     * behind that invoice's back.
     *
     * An `ISSUED` invoice is refused: cancelling it is a §14 act that consumes a second number for
     * the 381 Gutschrift and records a reason, and performing that implicitly inside a till storno
     * would hide a numbered legal document behind an unrelated button. A `DRAFT` consumed nothing
     * and describes a bill that no longer stands, so [deleteDraftFor] removes it with the storno.
     *
     * This closes a hole that predates 4c: a case-A bill could already be storno'd while its issued
     * invoice stood, leaving a §14 document for a reversed sale.
     */
    private fun requireNoIssuedInvoice(
        bill: BillRecord,
        action: String,
    ) {
        val invoice = invoices.liveInvoiceFor(bill.id) ?: return
        if (!invoice.issued) return
        throw PosException(
            PosErrorCode.SALES_INVOICE_IMMUTABLE,
            HttpStatusCode.Conflict,
            "Cannot $action bill ${bill.billNumber}: invoice ${invoice.invoiceNumber} was issued for it. " +
                "Cancel that invoice first — an issued invoice is only left through a 381 Gutschrift.",
        )
    }

    /**
     * A Bewirtungsbeleg documents a meal the guest may deduct, so it prints only for a standing sale
     * ([isStandingSale]). A Storno and its cancelled original no longer stand, and a receivable
     * clearing is a payment receipt. The plain receipt reprint stays open for every bill. The till
     * hides the button on the same predicate (CLAUDE.md rule 8).
     */
    private fun requireBewirtungsbelegable(bill: BillDto.BillResponseDto) {
        if (bill.isStandingSale()) return
        val cancelled = if (bill.relations.isCancelled) ", cancelled" else ""
        throw PosException(
            PosErrorCode.BILL_NOT_A_STANDING_SALE,
            HttpStatusCode.Conflict,
            "Bill ${bill.billNumber} is not a standing sale (${bill.relations.kind}$cancelled); " +
                "a Bewirtungsbeleg prints only for the original of a sale that was not cancelled.",
        )
    }

    /**
     * A Storno that re-opens [session] makes it the table's `currentSession` again. If the table was
     * freed after the sale and NEW guests now sit there (a different, open session is current),
     * re-opening would overwrite their session and hide it from the floor plan — so the storno is
     * refused before anything is written. The till then offers a Storno without re-opening
     * (`restoreSession = false`), which leaves the table alone. Same predicate as the till's
     * conflict dialog (CLAUDE.md rule 8).
     *
     * Only a completed session is re-opened, and a virtual table (counter voucher sale) is never
     * restored, so both pass. The table row is locked (`RTableRepository.lockRow`, a value-neutral `UPDATE`) and
     * read again as a record, so a party seated concurrently
     * (`RTableServiceImpl` opens a session under the same row lock) cannot slip past the check. No
     * session row lock is held here, so this respects table-before-session lock ordering.
     */
    private fun requireTableFreeForRestore(session: TableSessionRecord) {
        if (!session.completed) return
        val location = tables.findById(session.tableId) ?: return
        if (!location.isTakeaway && location.isVirtual) return
        if (!tables.lockRow(session.tableId)) return
        val table = tables.findById(session.tableId) ?: return
        val current = table.currentSession ?: return
        if (current.id == session.id || current.completed) return
        throw PosException(
            PosErrorCode.TABLE_HAS_ACTIVE_SESSION,
            HttpStatusCode.Conflict,
            "Cannot re-open session ${session.id}: table ${table.id} is occupied by session " +
                "${current.id}. Storno without re-opening the table (restoreSession=false).",
        )
    }

    /** Removes a `DRAFT` invoice that describes a bill being reversed. It consumed no number. */
    private fun deleteDraftFor(bill: BillRecord) {
        invoices.deleteDraftInvoiceFor(bill.id)
    }

    override suspend fun deleteBill(
        employeeId: String,
        deviceId: String,
        billId: String,
        deletingReason: String?,
        restoreSession: Boolean,
    ) {
        val call = StornoCall(employeeId, deviceId, billId, deletingReason, restoreSession)
        // The audit wraps the retries, as for the sale: a conflict a retry resolves is contention, not a failure.
        val written =
            auditor.audited(deleteBillAudit(call)) {
                BillWriteConflict.retrying(operationName = "deleteBill(employeeId=$employeeId, billNumber=$billId, deletingReason=$deletingReason)") {
                    val settings = prepareBill()
                    val reserved = mutableListOf<String>()
                    try {
                        tx.run(write = true, isolation = Isolation.REPEATABLE_READ) { stornoOf(call, settings, reserved) }
                    } finally {
                        // After the transaction ended either way: committed, the reverse bill holds the number; rolled
                        // back, nothing does (BillNumberTracker).
                        reserved.forEach { BillNumberTracker.release(it) }
                    }
                }
            }

        // After the commit only: a rolled-back storno must announce nothing.
        written.card?.let { NotificationService.notifyTableStatusUpdate(it) }

        // TSE signing, after the commit (BillSigner), whatever happens to the caller meanwhile.
        signUncancellable(listOf(written.signing))
    }

    /** One Storno request, as the route hands it over. */
    private data class StornoCall(
        val employeeId: String,
        val deviceId: String,
        val billId: String,
        val deletingReason: String?,
        val restoreSession: Boolean,
    )

    /**
     * The DELETE_BILL audit of one Storno. It names the bill that was REVERSED, not the reversal: `billId` is the
     * call's own subject, so a DELETE_BILL row carries the same entity_id its CREATE_BILL row did and the two join
     * into one bill's lifecycle. The reversal is named in entity_name.
     */
    private fun deleteBillAudit(call: StornoCall): AuditSpec<StornoWritten> =
        AuditSpec(
            context = "deleteBill(${call.billId})",
            employeeId = call.employeeId,
            operation = "DELETE_BILL",
            entityType = "BILL",
            deviceId = call.deviceId,
            auditEntity = { AuditEntityRef(id = call.billId, name = "Storno: ${it.reverseBillNumber}") },
        )

    /**
     * The Storno [call] asks for, on the caller's transaction, in today's order: the terminal and the fiscal-signing
     * guard (fail-fast, before the reverse bill exists, so a rejection rolls back nothing), the actor and the
     * station-account refusal (OS-b, not even under a step-up lending BILL_VOID, which does not change who acts), the
     * bill and [requireStornoable], the draft invoice (4c §9a), the restore guard, then the number (added to
     * [reserved], which the caller releases after the transaction ended) and [stornoInTransaction].
     */
    private fun stornoOf(
        call: StornoCall,
        settings: BillWriteSettings,
        reserved: MutableList<String>,
    ): StornoWritten {
        // requireSigningTerminal rejects non-terminal (admin-web) clients from fiscal ops and standardizes the
        // not-found code to CARD_TERMINAL_NOT_FOUND (TerminalSigningGuard). See TransactionSigningGuard for the rule.
        val terminal = requireSigningTerminal(terminals, call.deviceId, settings.tseMode)
        val actor = employees.getEmployeeById(UUID.fromString(call.employeeId)) ?: throw employeeNotFound(call.employeeId)
        requireMayBillAs(actor.role)

        val bill = bills.findRecord(call.billId.toLong()) ?: throw billNotFound(call.billId)
        val session = requireStornoable(bill, "delete")
        deleteDraftFor(bill)
        // Before the bill number is reserved: a refusal writes nothing.
        if (call.restoreSession) requireTableFreeForRestore(session)

        val billNumber = generateAndReserveBillNumber().also { reserved += it }
        return stornoInTransaction(
            bill = bill,
            session = session,
            terminal = terminal,
            context =
                StornoContext(
                    billNumber = billNumber,
                    freeText = call.deletingReason,
                    category = null,
                    mode = if (call.restoreSession) StornoMode.REOPEN_FOR_REBILLING else StornoMode.PLAIN,
                    logTag = "BillServiceImpl.deleteBill",
                ),
        )
    }

    /** One rebook request, as the route hands it over. */
    private data class RebookCall(
        val employeeId: String,
        val deviceId: String,
        val billId: String,
        val request: BillDto.RebookRequestDto,
        /** What the route resolved the caller to hold; `BILL_VOID` lets the rebook lower the tip. */
        val actorCapabilities: Set<Capability>,
    )

    /** What a rebook's Phase 1 committed, for its TSE phase and its audit row. */
    private data class RebookWritten(
        val stornoNumber: String,
        val newBillNumber: String,
        val newBillId: Long,
        val stornoSigning: BillSigning,
        val newBillSigning: BillSigning,
    ) {
        /** The REBOOK_BILL row's `after_state`: the three Belege by id and number — not the TSE payloads. */
        fun toAuditJson(rebookedBillId: String): String =
            buildJsonObject {
                put("rebookedBillId", rebookedBillId.toLongOrNull())
                put("stornoBillId", stornoSigning.billId)
                put("stornoBillNumber", stornoNumber)
                put("newBillId", newBillId)
                put("newBillNumber", newBillNumber)
            }.toString()
    }

    override suspend fun rebookBill(
        employeeId: String,
        deviceId: String,
        billId: String,
        request: BillDto.RebookRequestDto,
        actorCapabilities: Set<Capability>,
    ): BillDto.BillResponseDto {
        val call = RebookCall(employeeId, deviceId, billId, request, actorCapabilities)
        // Phase 1: one DB transaction (retryable) — Storno + Neubuchung, collect both TSE payloads. The audit wraps
        // the retries, as for the sale: a conflict a retry resolves is contention, not a failure.
        val written =
            auditor.audited(rebookBillAudit(call)) {
                BillWriteConflict.retrying(operationName = "rebookBill(employeeId=$employeeId, billId=$billId)") { rebookCommitted(call) }
            }

        // Phase 2, after the commit: Storno first, then the Neubuchung — each signed or queued like any bill.
        signRebook(written)
        return tx.run { detailOf(written.newBillId) ?: throw billNotFound(written.newBillId.toString()) }
    }

    /**
     * The REBOOK_BILL audit of one rebook. It names the bill that was rebooked — the call's own subject, as for
     * DELETE_BILL — so the row joins that bill's lifecycle; the Storno and the Neubuchung are named.
     */
    private fun rebookBillAudit(call: RebookCall): AuditSpec<RebookWritten> =
        AuditSpec(
            context = "rebookBill(${call.billId})",
            employeeId = call.employeeId,
            operation = "REBOOK_BILL",
            entityType = "BILL",
            deviceId = call.deviceId,
            auditEntity = { AuditEntityRef(id = call.billId, name = "Zahlartwechsel: ${it.stornoNumber} / ${it.newBillNumber}") },
            auditState = { it.toAuditJson(rebookedBillId = call.billId) },
        )

    /**
     * Signs both Belege of a committed rebook, Storno first ([signUncancellable]). Under FAIL the Storno's
     * signing error is held until the Neubuchung was attempted too: both bills are already committed, and a
     * Neubuchung left without any signing attempt would stay unsigned without even a queue entry. The Storno's
     * error is the one thrown; a Neubuchung error rides along as suppressed, so neither is lost.
     */
    private suspend fun signRebook(written: RebookWritten) = signUncancellable(listOf(written.stornoSigning, written.newBillSigning))

    /**
     * Signs [signings] of a committed Storno or rebook in their order, each attempt and its recorded outcome under
     * `NonCancellable`: a Storno Beleg left PENDING is never signed later (`TsePendingSweeper` sweeps forward sales
     * only), so a cancelled caller must not stop its attempt, nor the next Beleg's — each Beleg's link is recorded
     * before the next one is attempted. The caller's cancellation is then rethrown with every FAIL-mode error
     * attached as suppressed; without one, the first FAIL-mode error (503 `TSE_SIGNING_FAILED`, the bills stay
     * committed) is thrown with the later ones suppressed.
     */
    private suspend fun signUncancellable(signings: List<BillSigning>) {
        var failures: List<PosException> = emptyList()
        try {
            withContext(NonCancellable) { failures = signings.mapNotNull { signingFailureOf(it) } }
            currentCoroutineContext().ensureActive()
        } catch (e: CancellationException) {
            failures.forEach(e::addSuppressed)
            throw e
        }
        val first = failures.firstOrNull() ?: return
        failures.drop(1).forEach(first::addSuppressed)
        throw first
    }

    /** [BillSigner.signOrQueue], with its FAIL-mode error returned instead of thrown. */
    private suspend fun signingFailureOf(signing: BillSigning): PosException? =
        try {
            signer.signOrQueue(signing)
            null
        } catch (e: PosException) {
            e
        }

    /**
     * One rebook attempt: [prepareBill] (the shop settings and the month's bill-number seed, before the transaction),
     * then [rebookWithinTx] in one REPEATABLE_READ write transaction. Both numbers are released after the transaction
     * ended either way — after a commit the rows hold them, after a rollback nothing does. The Storno's number and the
     * Neubuchung's, drawn by [writeSale], go into the same list.
     */
    private suspend fun rebookCommitted(call: RebookCall): RebookWritten {
        val settings = prepareBill()
        val reserved = mutableListOf<String>()
        try {
            return tx.run(write = true, isolation = Isolation.REPEATABLE_READ) { rebookWithinTx(call, settings, reserved) }
        } finally {
            reserved.forEach { BillNumberTracker.release(it) }
        }
    }

    /**
     * Zahlartwechsel as Storno + Neubuchung, inside the caller's transaction, on records. Every refusal throws
     * before anything is written, or rolls the whole transaction back — Storno, restored vouchers
     * and the deleted draft invoice included. Takes no table or session lock: the
     * table and its session are left as they are, and a second rebook or Storno of the bill conflicts on the
     * original's UPDATE.
     */
    private fun rebookWithinTx(
        call: RebookCall,
        settings: BillWriteSettings,
        reservedNumbers: MutableList<String>,
    ): RebookWritten {
        val terminal = requireSigningTerminal(terminals, call.deviceId, settings.tseMode)
        requireRebookActor(call.employeeId)

        val original = bills.findRecord(call.billId.toLong()) ?: throw billNotFound(call.billId)
        val view = views.viewsOf(listOf(original)).single()
        requireRebookable(view)
        val session = requireStornoable(original, action = "rebook")
        val tips = requireRebookTender(view, call.request, mayLowerTip = Capability.BILL_VOID in call.actorCapabilities)

        // 4c §9a: a draft invoice goes with the storno; the Neubuchung can be invoiced afresh.
        deleteDraftFor(original)
        val stornoNumber = generateAndReserveBillNumber().also { reservedNumbers += it }
        val storno =
            stornoInTransaction(
                bill = original,
                session = session,
                terminal = terminal,
                context =
                    StornoContext(
                        billNumber = stornoNumber,
                        freeText = "Zahlartwechsel",
                        category = StornoReason.ZAHLARTWECHSEL,
                        mode = StornoMode.REBOOK,
                        logTag = "BillServiceImpl.rebookBill",
                    ),
            )

        // The Neubuchung bills under the original's seller; no cross-employee rule applies to it.
        val saleSettings = settings.copy(allowCrossEmployeeBilling = false)
        val newBill = bookRebookedSale(RebookSale(original, session, storno, tips, call), terminal, saleSettings, reservedNumbers)
        bills.setRebooks(newBill.billId, original.id)

        logger.info("BillServiceImpl.rebookBill: ${original.billNumber} rebooked as ${newBill.billNumber} via Storno ${storno.reverseBillNumber}")
        return RebookWritten(
            stornoNumber = storno.reverseBillNumber,
            newBillNumber = newBill.billNumber,
            newBillId = newBill.billId,
            stornoSigning = storno.signing,
            // Built from the new bill's stored rows, after every one of them is in place.
            newBillSigning = newBill.signing.copy(logTag = "BillServiceImpl.rebookBill"),
        )
    }

    /** The acting person exists and may bill — a station account may not (OS-b). */
    private fun requireRebookActor(employeeId: String) {
        val actor = employees.getEmployeeById(UUID.fromString(employeeId)) ?: throw employeeNotFound(employeeId)
        requireMayBillAs(actor.role)
    }

    /**
     * The bill is a standing sale the rebook supports ([RebookEligibility], the rule the till's
     * `isRebookable` reads too). A cancelled original — stornoed or already rebooked — is refused as
     * already cancelled, exactly as `deleteBill` refuses it; a Storno Beleg is not a sale at all.
     */
    private fun requireRebookable(bill: BillView) {
        val refusal = RebookEligibility.refusal(bill.rebookFacts()) ?: return
        throw when (refusal) {
            RebookEligibility.Refusal.NOT_A_STANDING_SALE ->
                if (bill.deletedBillId == null) {
                    billAlreadyDeleted(bill.id.toString())
                } else {
                    PosException(
                        PosErrorCode.BILL_NOT_A_STANDING_SALE,
                        HttpStatusCode.Conflict,
                        "Bill ${bill.billNumber} is a Storno Beleg; only a standing sale can be rebooked",
                    )
                }
            RebookEligibility.Refusal.UNSUPPORTED ->
                PosException(
                    PosErrorCode.BILL_REBOOK_UNSUPPORTED,
                    HttpStatusCode.Conflict,
                    "Bill ${bill.billNumber} sells a gift voucher or clears an invoice; storno it and bill again by hand",
                )
        }
    }

    /**
     * The requested tender is well formed, covers exactly the bill total (after promotions) plus the
     * new tip, names existing, active payment types, and changes something ([RebookTender], the rule the
     * till's confirm button reads too). Lowering the tip additionally needs `BILL_VOID` ([mayLowerTip]).
     * Must run before the Storno refunds the original's payments. Returns the Neubuchung's tip as
     * stored money.
     */
    private fun requireRebookTender(
        bill: BillView,
        request: BillDto.RebookRequestDto,
        mayLowerTip: Boolean,
    ): BigDecimal {
        val tips = request.tips.toBigDecimalOrNull() ?: throw validationFailed("tips is not a number: ${request.tips}")
        val payments =
            request.payments.map { payment ->
                val amount =
                    payment.amount.toBigDecimalOrNull()
                        ?: throw validationFailed("payment amount is not a number: ${payment.amount}")
                payment.paymentTypeId to amount
            }
        val requested =
            RebookTender(
                payments = payments.map { (typeId, amount) -> typeId to amount.toDecimal() },
                tip = tips.toDecimal(),
                vouchers = request.voucherRedeem.map { it.voucherNumber },
            )
        if (!requested.isWellFormed()) {
            throw validationFailed("Every payment must be positive with at most two decimals, the tip not negative")
        }
        val billTotal = bill.billAmount - bill.promotionAmount
        if (!requested.balances(billTotal.toDecimal())) {
            throw paymentTotalMismatch((billTotal + tips).toPlainString(), payments.sumOf { it.second }.toPlainString())
        }
        val current = bill.currentTender()
        if (!requested.changesFrom(current)) {
            throw PosException(
                PosErrorCode.BILL_REBOOK_NO_CHANGE,
                HttpStatusCode.Conflict,
                "The requested tender, vouchers and tip equal those of bill ${bill.billNumber}; nothing to rebook",
            )
        }
        if (requested.lowersTipFrom(current) && !mayLowerTip) {
            throw PosException(
                PosErrorCode.BILL_REBOOK_TIP_DECREASE_FORBIDDEN,
                HttpStatusCode.Forbidden,
                "Lowering the tip of bill ${bill.billNumber} from ${bill.tips.toDecimalString()} to ${tips.toDecimalString()} requires BILL_VOID",
            )
        }
        payments.forEach { (typeId, _) -> requireActivePaymentType(types, typeId) }
        return tips
    }

    /** The bill's standing tender: its completed payments (by id), their redeemed vouchers and its tip. */
    private fun BillView.currentTender(): RebookTender {
        val completed = payments.filter { it.paymentStatus == PaymentStatus.COMPLETED }
        val voucherOf = redeems.associate { it.paymentId to it.voucherNumber }
        return RebookTender(
            payments = completed.map { it.paymentTypeId to it.amount.toDecimal() },
            tip = tips.toDecimal(),
            vouchers = completed.mapNotNull { voucherOf[it.id] },
        )
    }

    private fun BigDecimal.toDecimal(): Decimal = Decimal.parse(toPlainString())

    /** Everything the Neubuchung is booked from. */
    private data class RebookSale(
        val original: BillRecord,
        /** The original's session, completed by the original; the duplicated items are back on it. */
        val session: TableSessionRecord,
        val storno: StornoWritten,
        /** The Neubuchung's whole tip, validated by [requireRebookTender]. */
        val tips: BigDecimal,
        val call: RebookCall,
    )

    /**
     * Books the Storno's duplicated items again as a new bill through the ordinary sale write ([writeSale]): under the
     * ORIGINAL seller, with the original's tip recipient and training flag, the requested tender and tip, and the
     * original's promotions re-applied as of the original's close, signed under [terminal]. The session was completed
     * by the original and stays completed; the table is not touched (new guests may sit there). Runs on the rebook's
     * transaction; the drawn number joins [reservedNumbers].
     */
    private fun bookRebookedSale(
        sale: RebookSale,
        terminal: TerminalRecord,
        settings: BillWriteSettings,
        reservedNumbers: MutableList<String>,
    ): WrittenBill {
        val original = sale.original
        val sellerId = original.employeeId
        val write =
            SaleWrite(
                employee = employees.getEmployeeById(sellerId) ?: throw employeeNotFound(sellerId.toString()),
                session = sessions.findById(sale.session.id) ?: throw sessionNotFound(sale.session.id),
                orderItemIds =
                    sale.storno.duplicatedFrom.values
                        .toList(),
                billAmount = original.billAmount.toBigDecimal(),
                tips = sale.tips,
                payments = sale.call.request.payments,
                voucherRedeems = sale.call.request.voucherRedeem,
                promotionRequests = promotionRequestsFor(original.id, sale.storno.duplicatedFrom),
                terminal = terminal,
                skipSessionCompletion = true,
                rebookBasis =
                    RebookBasis(
                        promotionsAsOf = original.endTime,
                        isTraining = original.isTraining,
                        tipRecipient = original.tipRecipient,
                    ),
            )
        val newBill =
            try {
                writeSale(write, settings, reservedNumbers)
            } catch (e: PosException) {
                // The tender was checked to cover billAmount − the ORIGINAL promotion amount + tip,
                // with billAmount and tip unchanged, so a total mismatch here can only mean the
                // re-applied promotions deduct a different amount today.
                if (e.code == PosErrorCode.PAYMENT_TOTAL_MISMATCH) throw rebookPromotionChanged(original.billNumber)
                throw e
            }
        // Unreachable backstop: writeSale's total check already caught a different promotion amount above. Kept so a
        // future change to that check cannot let a drifted promotion through.
        val promotionAmount = checkNotNull(bills.findRecord(newBill.billId)) { "bill ${newBill.billId} vanished" }.promotionAmount
        if (promotionAmount.toBigDecimal().compareTo(original.promotionAmount.toBigDecimal()) != 0) {
            throw rebookPromotionChanged(original.billNumber)
        }
        return newBill
    }

    /**
     * Bill [billId]'s promotions as apply-requests for the Neubuchung, in the order they were applied (by id); an
     * item-specific one is re-pointed at the duplicate of the item it discounted ([duplicatedFrom]: original line id →
     * duplicate id).
     */
    private fun promotionRequestsFor(
        billId: Long,
        duplicatedFrom: Map<Long, Long>,
    ): List<PromotionDto.PromotionApplyRequestDto> =
        billPromotions.byBill(billId).map { applied ->
            PromotionDto.PromotionApplyRequestDto(
                promotionId = applied.promotionId,
                orderItemId = applied.orderItemId?.let(duplicatedFrom::getValue),
            )
        }

    private fun rebookPromotionChanged(billNumber: String) =
        PosException(
            PosErrorCode.BILL_REBOOK_PROMOTION_CHANGED,
            HttpStatusCode.Conflict,
            "A promotion on bill $billNumber changed since the sale; storno and bill again",
        )

    /** The checks a Storno needs on the bill itself; runs inside the caller's transaction. Returns the bill's session. */
    private fun requireStornoable(
        bill: BillRecord,
        action: String,
    ): TableSessionRecord {
        if (bill.deletingReason != null || bill.deletedBillId != null) {
            throw billAlreadyDeleted(bill.id.toString())
        }

        // Round-3 KABS-1: once the business day is closed, the bill's data is
        // frozen into an exported Kassenabschluss. A storno would stamp
        // reversedByBill on the ORIGINAL's redemptions (silently rewriting the
        // closed closing's businesscases) and its cash refund would never reach
        // the current closing's balance.
        if (bill.zbonId != null) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.Conflict,
                "Cannot $action bill: business day of bill ${bill.id} is already closed (Z-Bon exists). " +
                    "Book the correction as a new negative sale or Kassenbuch entry.",
            )
        }

        // 4c §9a: an issued invoice blocks the storno.
        requireNoIssuedInvoice(bill, action)

        return sessions.findById(bill.tableSessionId)
            ?: throw PosException(
                PosErrorCode.TABLE_HAS_NO_SESSION,
                HttpStatusCode.NotFound,
                "TableSession not found: ${bill.tableSessionId}",
            )
    }

    /** What a Storno wrote, for the caller's TSE phase and notifications. */
    private data class StornoWritten(
        val reverseBillId: Long,
        val reverseBillNumber: String,
        /** The Storno Beleg's signing, its payload built from the rows as stored. */
        val signing: BillSigning,
        /** Original billed item id → its re-billable duplicate's id (item-specific promotions follow it). */
        val duplicatedFrom: Map<Long, Long>,
        /**
         * The card of the real table whose session a [StornoMode.REOPEN_FOR_REBILLING] Storno handed the items back
         * to — re-opened if it was completed, or still live after a partial bill. Its open amount changed, so the
         * caller announces it after the commit. Null for [StornoMode.PLAIN], [StornoMode.REBOOK] (the Neubuchung pays
         * the copies at once, the open amount is unchanged) and virtual tables.
         */
        val card: NotificationDto.TableStatusUpdateDto?,
    )

    /** Why and how a Storno is booked. */
    private data class StornoContext(
        /**
         * The Storno Beleg's number, already reserved by the caller — who releases it after the transaction ended,
         * committed or not (`BillNumberTracker.release` in its `finally`).
         */
        val billNumber: String,
        val freeText: String?,
        val category: StornoReason?,
        val mode: StornoMode,
        /** Prefix for log lines, e.g. `BillServiceImpl.deleteBill`. */
        val logTag: String,
    )

    /** What a Storno does with the bill's table session and its items, besides reversing the sale. */
    private enum class StornoMode {
        /**
         * Ordinary Storno, switch on: reopen the session/table and hand back for re-billing the items
         * that came from an order and items that were themselves re-billed duplicates
         * (`duplicatedFromBill`, no order) — only legacy order-less lines (the removed quick sale)
         * are skipped. Guarded by [requireTableFreeForRestore] before the bill number is reserved.
         */
        REOPEN_FOR_REBILLING,

        /**
         * Ordinary Storno, switch off: session and table untouched (new guests may sit there), no
         * items duplicated, an unused sold voucher invalidated — it dies with the sale.
         */
        PLAIN,

        /**
         * Zahlartwechsel: table and session untouched, every billed item duplicated for the
         * immediate Neubuchung, no table guard. Never invalidates a voucher (a rebook refuses
         * gift-voucher sales).
         */
        REBOOK,
    }

    /**
     * Performs a full bill Storno (Belegstorno) per DSFinV-K — see [BillService.deleteBill].
     * Books the Storno Beleg for [bill] on the caller's transaction, in this order: the reverse bill, the refunded
     * COMPLETED payments, the restored vouchers, the negated VAT rows (in the original's id order), the original
     * marked reversed, and — per [StornoContext.mode] — the session re-opened and/or the items duplicated back to it
     * for re-billing. Only [StornoMode.REOPEN_FOR_REBILLING] touches the table; [StornoMode.PLAIN] and
     * [StornoMode.REBOOK] leave it and its session exactly as they are (a Zahlartwechsel re-bills at once and must not
     * reopen a table that new guests may occupy). The signing payload is built from the reverse bill and the refunded
     * payments as stored, and the card after every write.
     */
    private fun stornoInTransaction(
        bill: BillRecord,
        session: TableSessionRecord,
        terminal: TerminalRecord,
        context: StornoContext,
    ): StornoWritten {
        val reverseBillId = insertReverseBill(bill, session, terminal, context)
        val reverseBillNumber = context.billNumber

        // Refund the bill's completed payments, restore voucher balances, and stamp their redemptions as reversed for
        // the Z-Bon. The restore is a compare-and-set through the ledger (a training bill never debited a real
        // balance, so it restores none).
        val refundedIds = payments.byBill(bill.id).filter { it.paymentStatus == PaymentStatus.COMPLETED }.map { it.id }
        payments.refund(refundedIds, reverseBillId, currentTimeStamp())
        voucherLedger.reverseRedemptions(refundedIds, reverseBillId, restoreBalances = !bill.isTraining)

        // The VAT rows, negated, in the original's id order.
        val originalVat = vatDetails.byBill(bill.id)
        vatDetails.insertAll(
            originalVat.map { row ->
                NewBillVatDetail(
                    billId = reverseBillId,
                    vatId = row.vatId,
                    vatAmount = -row.vatAmount,
                    netAmount = -row.netAmount,
                    totalAmount = -row.totalAmount,
                )
            },
        )
        logger.info("${context.logTag}: reversed ${originalVat.size} VAT details for reverse bill $reverseBillNumber")

        bills.markReversed(bill.id, reverseBillNumber + " : " + context.freeText)

        // The signing payload, from the rows as stored — what TsePendingSweeper rebuilds later. The 5th slot carries
        // the original's non-taxable tip, negated (a pre-2026-09-16 original whose tip is a 0 % row, copied above
        // already, contributes ZERO): the same formula DsfinvkExportServiceImpl.generateBonkopfUst uses for the
        // Storno's key-5 row, so the signed WORM payload and the export read one formula.
        val refunded = payments.byBill(bill.id).filter { it.id in refundedIds }
        val processData =
            ProcessDataBuilder.buildKassenbeleg(
                KassenbelegInput.forStorno(
                    original = bill,
                    originalVatTotals = originalVat.map { it.totalAmount.toBigDecimal() },
                    reverseVat = vatDetails.byBill(reverseBillId),
                    refunded = refunded,
                ),
            )

        val handBack = handBackItems(bill, session, context)
        logger.info("${context.logTag}: completed original=${bill.billNumber}, reverse=$reverseBillNumber")
        return StornoWritten(
            reverseBillId = reverseBillId,
            reverseBillNumber = reverseBillNumber,
            signing =
                BillSigning(
                    billId = reverseBillId,
                    billNumber = reverseBillNumber,
                    processData = processData,
                    clientId = terminal.clientId,
                    logTag = context.logTag,
                    isReversal = true,
                ),
            duplicatedFrom = handBack.duplicatedFrom,
            card = handBack.card,
        )
    }

    /**
     * The Storno Beleg's row: the original's amounts negated, its seller, tip recipient and training flag, the reason,
     * and [terminal], persisted so TsePendingSweeper can rebuild the signing client. Returns its id.
     */
    private fun insertReverseBill(
        bill: BillRecord,
        session: TableSessionRecord,
        terminal: TerminalRecord,
        context: StornoContext,
    ): Long {
        val reverseBillId =
            bills.insert(
                NewBill(
                    billNumber = context.billNumber,
                    employeeId = bill.employeeId,
                    tipRecipient = bill.tipRecipient,
                    tableSessionId = session.id,
                    billAmount = -bill.billAmount,
                    discountAmount = -bill.discountAmount,
                    promotionAmount = -bill.promotionAmount,
                    paidAmount = -bill.paidAmount,
                    tips = -bill.tips,
                    startTime = currentTimeStamp(),
                    endTime = currentTimeStamp(),
                    isTraining = bill.isTraining,
                    terminalId = terminal.id,
                    deletedBillId = bill.id,
                    deletingReason = context.freeText,
                    stornoReason = context.category,
                ),
            )
        logger.info(
            "${context.logTag}: reverse bill created id=$reverseBillId, number=${context.billNumber} for original bill ${bill.billNumber}, training=${bill.isTraining}",
        )
        return reverseBillId
    }

    /** What a Storno did with the billed items: the duplicates it made, and the card of the table it re-opened. */
    private data class HandBack(
        val duplicatedFrom: Map<Long, Long>,
        val card: NotificationDto.TableStatusUpdateDto?,
    )

    /**
     * The virtual-table (counter voucher sale) vs table-session part of a Storno. A virtual table has no seating to
     * hand back, so a Storno there only invalidates the voucher; a [StornoMode.PLAIN] Storno leaves the session
     * closed and invalidates unused sold vouchers; otherwise the items are duplicated back to the session (DSFinV-K
     * compliant re-billing), and a [StornoMode.REOPEN_FOR_REBILLING] Storno re-opens a completed session and its
     * table and returns the table's card, built after the items were re-added so its open amount is the restored one.
     */
    private fun handBackItems(
        bill: BillRecord,
        session: TableSessionRecord,
        context: StornoContext,
    ): HandBack {
        val table = checkNotNull(tables.findById(session.tableId)) { "session ${session.id} points at missing table ${session.tableId}" }
        val billedItems = orderItems.byBills(listOf(bill.id))
        // Batched lookups: one query for all snapshotted extras of the billed items, one for all vouchers
        // referencing them. Read-only; write order unchanged.
        val billedItemIds = billedItems.map { it.id }
        val extrasByItemId = orderItems.extrasOf(billedItemIds)
        val vouchersByItemId: Map<Long, VoucherRecord> = voucherLedger.vouchersForItems(billedItemIds)

        // A sold voucher that is not handed back for re-billing dies with the sale — unless it was already (partly)
        // spent.
        fun invalidateUnusedVoucher(voucher: VoucherRecord?) {
            if (voucher != null &&
                voucherLedger.invalidateIfUnused(voucher.id, "Storno: ${context.billNumber}", VoucherInvalidationSource.BILL_STORNO)
            ) {
                logger.info("${context.logTag}: invalidated voucher ${voucher.voucherNumber} for Storno without re-billing")
            }
        }

        if (!table.isTakeaway && table.isVirtual) {
            val voucherItem = billedItems.firstOrNull { it.productNumber == "VOU" }
            invalidateUnusedVoucher(voucherItem?.let { vouchersByItemId[it.id] })
            logger.info("${context.logTag}: virtual-table bill — skipped session/table restoration")
            return HandBack(emptyMap(), card = null)
        }
        if (context.mode == StornoMode.PLAIN) {
            // The cashier chose a plain Storno: the session stays completed, the table is untouched (it may seat new
            // guests), and nothing is copied for re-billing. The reverse bill already cancels the sale.
            billedItems
                .filter { it.productNumber == "VOU" }
                .forEach { invalidateUnusedVoucher(vouchersByItemId[it.id]) }
            logger.info("${context.logTag}: restoreSession=false — session ${session.id} left closed, no items duplicated")
            return HandBack(emptyMap(), card = null)
        }

        val reopening = context.mode == StornoMode.REOPEN_FOR_REBILLING
        if (reopening && session.completed) {
            sessions.reopen(session.id)
            tables.occupy(session.tableId, session.id)
            logger.info("${context.logTag}: session ${session.id} restored after bill Storno")
        }

        val duplicated = linkedMapOf<Long, Long>()
        billedItems
            .filter { context.mode == StornoMode.REBOOK || it.orderId != null || it.duplicatedFromBillId != null }
            .forEach { originalItem ->
                val duplicateId = duplicateItem(bill.id, originalItem, extrasByItemId[originalItem.id].orEmpty())
                if (originalItem.productNumber == "VOU") {
                    vouchersByItemId[originalItem.id]?.let { voucher ->
                        voucherLedger.relink(voucher.id, duplicateId)
                        logger.info("${context.logTag}: re-linked voucher ${voucher.voucherNumber} to duplicated item $duplicateId")
                    }
                }
                duplicated[originalItem.id] = duplicateId
            }
        logger.info(
            "${context.logTag}: duplicated ${duplicated.size} items from canceled bill ${bill.billNumber} for re-billing (skipped ${billedItems.size - duplicated.size} order-less items)",
        )

        // Built after the items were re-added, so the card's open amount is the restored one. The floor plans kept
        // showing the table "Frei" until a restart (E2E-2026-09-18 #11), and a reopen into a session that was still
        // open (partial bill) kept the old amount on every card (emu18 NOTE-g).
        val card =
            if (reopening) {
                val now = checkNotNull(tables.findById(session.tableId)) { "table ${session.tableId} vanished" }
                cards.card(now.id, now.tableStatus, owner = session.employeeId, session = session.toCardRef())
            } else {
                null
            }
        return HandBack(duplicated, card)
    }

    /**
     * An OPEN, order-less copy of [original] on its session for re-billing, marked as duplicated from bill
     * [billId], with its snapshotted options copied (their `group_id` is not copied, as before). Returns its id.
     */
    private fun duplicateItem(
        billId: Long,
        original: OrderItemRecord,
        extras: List<ItemExtraRecord>,
    ): Long {
        val duplicateId =
            orderItems.insert(
                NewOrderItem(
                    orderId = null,
                    sessionId = original.sessionId,
                    productId = original.productId,
                    unitPrice = original.unitPrice,
                    finalPrice = original.finalPrice,
                    vatId = original.vatId,
                    discount = original.discount,
                    customPrice = original.customPrice,
                    takeAway = original.takeAway,
                    sideNotes = original.sideNotes,
                    duplicatedFromBillId = billId,
                    transferred = original.transferred,
                ),
            )
        orderItems.insertExtras(
            extras.map { extra ->
                NewItemExtra(
                    orderItemId = duplicateId,
                    productExtrasId = extra.productExtrasId,
                    optionName = extra.optionName,
                    priceDelta = extra.priceDelta,
                    groupName = extra.groupName,
                    groupId = null,
                    quantity = extra.quantity,
                )
            },
        )
        return duplicateId
    }

    override suspend fun getBillSummaries(
        offset: Int,
        limit: Int,
        includeDeleted: Boolean,
    ): List<BillDto.BillSummaryDto> =
        tx.run {
            val page = bills.search(BillSearchFilter(includeDeleted = includeDeleted, offset = offset.toLong(), limit = limit))
            val relations = relationLoader.load(page.map { it.id }, invoices)
            views.viewsOf(page).map { it.toSummaryDto(relations.getValue(it.id)) }
        }

    override suspend fun searchBills(
        employeeId: String?,
        tableSessionId: Long?,
        startDate: LocalDateTime?,
        endDate: LocalDateTime?,
        minAmount: BigDecimal?,
        maxAmount: BigDecimal?,
        tipRecipient: String?,
        includeDeleted: Boolean,
        offset: Int,
        limit: Int,
        includeTraining: Boolean,
    ): List<BillDto.BillResponseDto> {
        // Same refusal the in-memory drop/take used to raise (IllegalArgumentException -> 400),
        // now raised before a negative value reaches the SQL OFFSET/LIMIT.
        require(offset >= 0) { "Requested element count $offset is less than zero." }
        require(limit >= 0) { "Requested element count $limit is less than zero." }
        val parsedTipRecipient =
            tipRecipient?.let {
                try {
                    TipRecipient.valueOf(it)
                } catch (e: Exception) {
                    throw PosException(
                        PosErrorCode.VALIDATION_FAILED,
                        HttpStatusCode.BadRequest,
                        "Invalid tipRecipient: expected EMPLOYEE or OWNER, got $it",
                    )
                }
            }
        val filter =
            BillSearchFilter(
                employeeId = employeeId?.let(UUID::fromString),
                tableSessionId = tableSessionId,
                start = startDate,
                end = endDate,
                minAmount = minAmount,
                maxAmount = maxAmount,
                tipRecipient = parsedTipRecipient,
                includeDeleted = includeDeleted,
                includeTraining = includeTraining,
                offset = offset.toLong(),
                limit = limit,
            )
        return tx.run { responsesOf(bills.search(filter), withNote = false) }
    }

    override suspend fun getBillStatistics(
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        includeDeleted: Boolean,
    ): BillDto.BillStatisticsDto =
        tx.run {
            val inWindow = bills.search(BillSearchFilter(start = startDate, end = endDate, includeDeleted = includeDeleted))

            // Summed exactly in Kotlin (BigDecimal), never in SQL.
            val totalRevenue = inWindow.fold(BigDecimal.ZERO) { sum, bill -> sum + bill.billAmount.toBigDecimal() }
            val totalTips = inWindow.fold(BigDecimal.ZERO) { sum, bill -> sum + bill.tips.toBigDecimal() }
            val totalCount = inWindow.size.toLong()
            val deletedCount = inWindow.count { it.deletedBillId != null }.toLong()
            val voucherCount = views.redemptionCountOf(inWindow.map { it.id }).toLong()

            val averageAmount =
                if (totalCount > 0) {
                    totalRevenue.divide(BigDecimal.valueOf(totalCount), 2, RoundingMode.HALF_UP)
                } else {
                    BigDecimal.ZERO
                }

            BillDto.BillStatisticsDto(
                totalBills = totalCount,
                totalRevenue = formatDecimal(totalRevenue),
                totalTips = formatDecimal(totalTips),
                averageBillAmount = formatDecimal(averageAmount),
                deletedBills = deletedCount,
                billsWithVouchers = voucherCount,
                billsByEmployee = inWindow.groupBy { it.employeeId.toString() }.mapValues { it.value.size.toLong() },
                billsByTipRecipient = inWindow.groupBy { it.tipRecipient.name }.mapValues { it.value.size.toLong() },
            )
        }

    /** One payment [writeSale] booked, in request order. */
    private data class BookedPayment(
        val id: Long,
        val type: PaymentTypeRecord,
        val amount: BigDecimal,
    )

    /** One promotion [writeSale] applied: its row and what it deducted (before a cap). */
    private data class AppliedPromotion(
        val id: Long,
        val deducted: BigDecimal,
    )

    /**
     * Writes one sale on the caller's write transaction and returns what its commit hands on: the signing payload,
     * built from the stored rows, and the table card, built after the writes. Nothing here leaves the database: the
     * card is sent and the bill signed by [completeWritten], after the commit. The bill number drawn is added to
     * [reserved], which the caller releases after the transaction ended. Checks, exceptions and writes run in this
     * order: the bill row; the empty-items refusal; the lines (locked, checked, then PAID); the discount, payments,
     * voucher redemptions and promotions; the total check; the VAT rows and totals and the VAT-sum invariant; the
     * session completion or the partial card.
     *
     * Lock order (project-wide TABLE before SESSION; the sale's caller holds the first two, the rebook's caller holds
     * neither — it leaves the table and the session as they are, see [rebookWithinTx]):
     *  1. `r_table` (`RTableRepository.lockRow`), after an unlocked read of the session's table id;
     *  2. `table_session` (`TableSessionRepository.lockRow`, value-neutral);
     *  3. the month's `bill_number_sequence` row (the allocator's increment), and `EcrLocks.BILL_NUMBER_SEED` only when
     *     the month row is missing;
     *  4. the `t_order_item` rows ([OrderItemRepository.lockForBill]);
     *  5. `voucher` rows (the ledger's compare-and-set `UPDATE`).
     *
     * The bill never takes the rotation lock, 1003 or 1004. Order creation takes `r_table` first too, and writes it, so
     * the two meet on the table row; under REPEATABLE_READ the bill's table lock fails with a serialization error when
     * an order committed after its snapshot, and the retry sees the order's OPEN lines.
     */
    fun writeSale(
        sale: SaleWrite,
        settings: BillWriteSettings,
        reserved: MutableList<String>,
    ): WrittenBill {
        val employee = sale.employee
        val session = sale.session
        val basis = sale.rebookBasis

        // 1. The bill row, under a freshly drawn number. Training mode from the employee — or, on a Zahlartwechsel,
        // from the original, whatever the seller's training mode is today; likewise the tip recipient.
        val billNumber = generateAndReserveBillNumber().also { reserved += it }
        val isTraining = basis?.isTraining ?: employee.trainingMode
        val tipRecipient = basis?.tipRecipient ?: if (employee.role != EmployeeRole.ADMIN) TipRecipient.EMPLOYEE else TipRecipient.OWNER
        val billId =
            bills.insert(
                NewBill(
                    billNumber = billNumber,
                    employeeId = employee.id,
                    tipRecipient = tipRecipient,
                    tableSessionId = session.id,
                    billAmount = sale.billAmount.toDecimal(),
                    discountAmount = Decimal.ZERO,
                    promotionAmount = Decimal.ZERO,
                    paidAmount = Decimal.ZERO,
                    tips = sale.tips.toDecimal(),
                    startTime = session.startTime,
                    endTime = currentTimeStamp(),
                    isTraining = isTraining,
                    // Persisted so TsePendingSweeper can rebuild the signing client.
                    terminalId = sale.terminal.id,
                ),
            )
        logger.info("BillServiceImpl.writeSale: bill created id=$billId, number=$billNumber, training=$isTraining")

        // 2. The lines
        if (sale.orderItemIds.isEmpty()) {
            throw PosException(PosErrorCode.ORDER_HAS_NO_ITEMS, HttpStatusCode.BadRequest, "Order items cannot be empty")
        }
        val items = lockedOpenItems(sale.orderItemIds, session.id)
        orderItems.markPaid(items.map { it.id }, billId)

        // 3. The discount granted on the lines
        val totalDiscount =
            items
                .filter { it.discount.toBigDecimal() < BigDecimal.ONE }
                .sumOf { it.unitPrice.toBigDecimal() - it.finalPrice.toBigDecimal() }

        // 4. The payments, then the voucher legs among them
        if (sale.payments.isEmpty()) throw validationFailed("At least one payment must be provided")
        val booked =
            sale.payments.map { dto ->
                // A deactivated tender takes no new money (MD-06); its historic payments are untouched.
                val type = requireActivePaymentType(types, dto.paymentTypeId)
                val amount = toBigDecimal(dto.amount)
                val id =
                    payments.insert(
                        NewPayment(
                            billId = billId,
                            paymentTypeId = type.id,
                            amount = amount.toDecimal(),
                            status = PaymentStatus.COMPLETED,
                            paymentTime = currentTimeStamp(),
                            currency = settings.currency,
                            // Frozen here, never read live: editing the type later must not reclassify this settlement
                            // (slice 4c, spec §3.2).
                            createsReceivable = type.createsReceivable,
                        ),
                    )
                BookedPayment(id, type, amount)
            }
        val voucherPayments = booked.filter { it.type.isVoucher }
        if (voucherPayments.size != sale.voucherRedeems.size) {
            throw validationFailed(
                "Number of voucher payments (${voucherPayments.size}) does not match number of voucher redemptions (${sale.voucherRedeems.size})",
            )
        }
        voucherPayments.zip(sale.voucherRedeems).forEach { (payment, dto) -> redeemVoucher(payment, dto, isTraining) }

        // 4b. Promotional vouchers (Aktionsgutscheine)
        val promotion = applyPromotions(PromotionContext(sale, billId, items, employee.id))

        // 5. The total check
        val paidAmount = booked.fold(BigDecimal.ZERO) { sum, payment -> sum + payment.amount }
        val totalAmount = sale.billAmount - promotion.total + sale.tips
        if (totalAmount.compareTo(paidAmount) != 0) {
            throw paymentTotalMismatch(totalAmount.toPlainString(), paidAmount.toPlainString())
        }

        // 6. The VAT rows, the totals, the VAT-sum invariant
        val vatRows = vatRowsOf(VatBasis(billId, items, promotion, tipRecipient, sale.tips))
        vatDetails.insertAll(vatRows)
        bills.setTotals(billId, totalDiscount.toDecimal(), promotion.total.toDecimal(), paidAmount.toDecimal(), currentTimeStamp())
        requireVatSumBalances(vatRows, paidAmount, tipRecipient, sale.tips)

        // 7. The session: completed when no line is left OPEN, else the partial card
        val card = if (sale.skipSessionCompletion) null else sessionCardAfterSale(session, employee)

        // 8. The signing payload, from the rows as stored — what TsePendingSweeper rebuilds later.
        val stored = checkNotNull(bills.findRecord(billId)) { "bill $billId vanished in its own transaction" }
        val processData =
            ProcessDataBuilder.buildKassenbeleg(KassenbelegInput.forSale(stored, vatDetails.byBill(billId), payments.byBill(billId)))
        logger.info("BillServiceImpl.createBill: bill created id=$billId, number=$billNumber")
        return WrittenBill(
            billId = billId,
            billNumber = billNumber,
            signing =
                BillSigning(
                    billId = billId,
                    billNumber = billNumber,
                    processData = processData,
                    clientId = sale.terminal.clientId,
                    logTag = "BillServiceImpl.createBill",
                ),
            card = card,
        )
    }

    /**
     * The lines [ids] of session [sessionId], row-locked in one statement and checked in request order: 404
     * `ITEM_NOT_IN_SESSION` for a line of another session or none, 409 `ITEM_NOT_OPEN` for a line that is not OPEN —
     * a line named twice is PAID by its first mention, as before.
     */
    private fun lockedOpenItems(
        ids: List<Long>,
        sessionId: Long,
    ): List<OrderItemRecord> {
        orderItems.lockForBill(ids, sessionId)
        val inSession = orderItems.findByIds(ids).filter { it.sessionId == sessionId }.associateBy { it.id }
        val items = mutableListOf<OrderItemRecord>()
        ids.forEach { itemId ->
            val item =
                inSession[itemId]
                    ?: throw PosException(
                        PosErrorCode.ITEM_NOT_IN_SESSION,
                        HttpStatusCode.NotFound,
                        "OrderItem $itemId not found in session $sessionId",
                    )
            val status = if (items.any { it.id == itemId }) ItemStatus.PAID else item.itemStatus
            if (status != ItemStatus.OPEN) {
                throw PosException(
                    PosErrorCode.ITEM_NOT_OPEN,
                    HttpStatusCode.Conflict,
                    "Order item $itemId must be in OPEN status, current status: $status",
                )
            }
            items += item
        }
        return items
    }

    /** What the promotions of one sale are applied to. */
    private data class PromotionContext(
        val sale: SaleWrite,
        val billId: Long,
        val items: List<OrderItemRecord>,
        val appliedBy: UUID,
    )

    /** The promotions applied to one sale: the bill's (capped) total and each item-specific deduction by line. */
    private data class AppliedPromotions(
        val total: BigDecimal,
        val itemDeductions: Map<Long, BigDecimal>,
    )

    /**
     * Applies the sale's promotions, ITEM_SPECIFIC first, then BILL_WIDE, writing one `bill_promotion` row each; a
     * Zahlartwechsel ([SaleWrite.rebookBasis]) checks them as of the original's close. When the deductions exceed the
     * bill amount, the total is capped and the rows scaled to it (Round-3 INV-F3).
     */
    @OptIn(TestOnlyApi::class) // scaleDeductionsToCap: same-file production use of the test-visible helper
    private fun applyPromotions(context: PromotionContext): AppliedPromotions {
        val sale = context.sale
        val requests = sale.promotionRequests
        if (requests.isEmpty()) return AppliedPromotions(BigDecimal.ZERO, emptyMap())
        val basis = sale.rebookBasis
        val now = basis?.promotionsAsOf ?: currentTimeStamp()

        // Batch-fetch all referenced promotions in one query. Missing ids still fail lazily below so the first
        // offending entry in request order produces the same validation error as before.
        val promotionsById = promotions.findByIds(requests.map { it.promotionId }.distinct())
        requireCombinable(requests, promotionsById, basis)

        var totalPromotionAmount = BigDecimal.ZERO
        val itemPromotionDeductions = mutableMapOf<Long, BigDecimal>() // orderItemId -> deduction
        // Round-3 INV-F3: keep the created rows so, if the cap engages below, their deduction can be scaled to match
        // the capped bill.promotionAmount.
        val applied = mutableListOf<AppliedPromotion>()

        // Apply ITEM_SPECIFIC promotions first, then BILL_WIDE
        val sorted =
            requests.sortedBy { req ->
                val promo = promotionsById[req.promotionId] ?: throw promotionRefused(validationFailed("Promotion not found: ${req.promotionId}"), basis)
                if (promo.scope == PromotionScope.ITEM_SPECIFIC) 0 else 1
            }

        for (req in sorted) {
            val promotion = promotionsById[req.promotionId] ?: throw promotionRefused(validationFailed("Promotion not found: ${req.promotionId}"), basis)
            requireApplicable(promotion, req, sorted, now, basis)

            val discountValue = promotion.discountValue.toBigDecimal()
            val deductedAmount: BigDecimal =
                when (promotion.scope) {
                    PromotionScope.ITEM_SPECIFIC -> {
                        val targetItemId =
                            req.orderItemId ?: throw promotionRefused(validationFailed("orderItemId required for ITEM_SPECIFIC promotion"), basis)
                        val targetItem =
                            context.items.firstOrNull { it.id == targetItemId }
                                ?: throw validationFailed("Order item $targetItemId not found in bill items")
                        val targetProductId =
                            promotion.targetProductId
                                ?: throw promotionRefused(validationFailed("ITEM_SPECIFIC promotion ${promotion.name} has no target product"), basis)
                        if (targetItem.productId != targetProductId) {
                            throw promotionRefused(validationFailed("Order item product does not match promotion target product"), basis)
                        }
                        val finalPrice = targetItem.finalPrice.toBigDecimal()

                        // Stacked item promotions never take an item below zero: each deduction is bounded by what the
                        // promotions applied to this item EARLIER in the request left on it (ItemPromotionCap, the
                        // till's rule too), not by the whole finalPrice — two 8.00 promotions on a 10.00 item used to
                        // deduct 16.00 and sign a negative VAT row. The base is unchanged (a percentage is still of
                        // finalPrice), so a bill whose promotions never overlapped deducts exactly what it did before;
                        // one that finds nothing left deducts 0 and keeps its row.
                        val uncapped =
                            when (promotion.discountType) {
                                DiscountType.FIXED_AMOUNT -> discountValue
                                // TSER-3: a promotion deduction is a TERMINAL monetary amount, not an intermediate to
                                // be apportioned — it lands verbatim in the printed Beleg, in
                                // BillPromotion.deductedAmount, and via `groupTotal -= deduction` in a signed
                                // BillVatDetail bucket. Anhang I requires the signed Umsätze to carry EXACTLY two
                                // decimals and to match the printed Beleg, and fmtAmount truncates (DOWN), so a scale-4
                                // deduction left a sub-cent the truncation dropped. HALF_UP here matches the printed
                                // Beleg and makes the bucket scale-2 by construction, so DOWN and HALF_UP agree on
                                // every surface. BILL_WIDE rounds the same way: its scale-4 deduction made the bill
                                // total (26.7120) unpayable in cents.
                                DiscountType.PERCENTAGE -> (finalPrice * discountValue / BigDecimal(100)).setScale(2, RoundingMode.HALF_UP)
                                DiscountType.FREE_ITEM -> finalPrice
                            }
                        val alreadyDeducted = itemPromotionDeductions[targetItemId] ?: BigDecimal.ZERO
                        val capped =
                            ItemPromotionCap
                                .cap(
                                    deduction = uncapped.toDecimal(),
                                    itemPrice = finalPrice.toDecimal(),
                                    alreadyDeducted = alreadyDeducted.toDecimal(),
                                ).toPlainString()
                                .toBigDecimal()
                        itemPromotionDeductions[targetItemId] = alreadyDeducted + capped
                        capped
                    }
                    PromotionScope.BILL_WIDE -> {
                        val remainingBillTotal = sale.billAmount - totalPromotionAmount
                        when (promotion.discountType) {
                            DiscountType.FIXED_AMOUNT -> minOf(discountValue, remainingBillTotal)
                            DiscountType.PERCENTAGE -> (remainingBillTotal * discountValue / BigDecimal(100)).setScale(2, RoundingMode.HALF_UP)
                            DiscountType.FREE_ITEM -> throw validationFailed("FREE_ITEM not supported for BILL_WIDE scope")
                        }
                    }
                }

            // The bill_promotion audit row
            val rowId =
                billPromotions.insert(
                    NewBillPromotion(
                        billId = context.billId,
                        promotionId = promotion.id,
                        orderItemId = req.orderItemId?.let { id -> context.items.first { it.id == id }.id },
                        deductedAmount = deductedAmount.toDecimal(),
                        appliedBy = context.appliedBy,
                        appliedAt = currentTimeStamp(),
                    ),
                )
            applied += AppliedPromotion(rowId, deductedAmount)
            totalPromotionAmount += deductedAmount
        }

        // Cap total deductions to bill amount
        if (totalPromotionAmount > sale.billAmount) {
            // Round-3 INV-F3: keep the audit rows consistent with the capped header — the export derives Rabatt lines
            // from BillPromotion.deductedAmount and UMS_BRUTTO from bill.promotionAmount; scale the rows so
            // Σ deductedAmount == the capped total (last row absorbs the rounding remainder for a penny-exact sum).
            val scaled = scaleDeductionsToCap(applied.map { it.deducted }, sale.billAmount, totalPromotionAmount)
            applied.zip(scaled).forEach { (row, amount) -> billPromotions.setDeducted(row.id, amount.toDecimal()) }
            totalPromotionAmount = sale.billAmount
        }
        return AppliedPromotions(totalPromotionAmount, itemPromotionDeductions)
    }

    /**
     * A promotion flagged `combinable = false` ("Nicht mit anderen Aktionen kombinierbar") must be the ONLY promotion
     * on the bill. Counted by DISTINCT promotionId: the same id appearing twice is `isMultiUse` (one promotion applied
     * to several items), which is a different axis and stays governed by the per-scope rules. Runs BEFORE any
     * promotion is applied: no row, no deduction and no VAT-group mutation for a bill that is going to be rejected.
     */
    private fun requireCombinable(
        requests: List<PromotionDto.PromotionApplyRequestDto>,
        promotionsById: Map<Long, PromotionRecord>,
        basis: RebookBasis?,
    ) {
        val distinctPromotionIds = requests.map { it.promotionId }.distinct()
        if (distinctPromotionIds.size <= 1) return
        val nonCombinable = distinctPromotionIds.firstNotNullOfOrNull { id -> promotionsById[id]?.takeIf { !it.combinable } } ?: return
        throw promotionRefused(
            PosException(
                PosErrorCode.PROMOTION_NOT_COMBINABLE,
                HttpStatusCode.Conflict,
                "Promotion '${nonCombinable.name}' cannot be combined with other promotions",
            ),
            basis,
        )
    }

    /**
     * [promotion] is active (a Zahlartwechsel re-applies a promotion the guest already received, so its current active
     * flag does not matter), valid at [now], and applied within its per-bill rules among [sorted].
     */
    private fun requireApplicable(
        promotion: PromotionRecord,
        req: PromotionDto.PromotionApplyRequestDto,
        sorted: List<PromotionDto.PromotionApplyRequestDto>,
        now: LocalDateTime,
        basis: RebookBasis?,
    ) {
        if (basis == null && !promotion.isActive) {
            throw validationFailed("Promotion ${promotion.name} is not active")
        }
        if (promotion.validFrom > now) {
            throw promotionRefused(validationFailed("Promotion ${promotion.name} is not yet valid"), basis)
        }
        val validUntil = promotion.validUntil
        if (validUntil != null && validUntil < now) {
            throw promotionRefused(validationFailed("Promotion ${promotion.name} has expired"), basis)
        }
        when {
            promotion.scope == PromotionScope.BILL_WIDE -> {
                if (sorted.count { it.promotionId == req.promotionId } > 1) {
                    throw promotionRefused(validationFailed("BILL_WIDE promotion ${promotion.name} can only be applied once per bill"), basis)
                }
            }
            promotion.scope == PromotionScope.ITEM_SPECIFIC && !promotion.isMultiUse -> {
                if (sorted.count { it.promotionId == req.promotionId } > 1) {
                    throw promotionRefused(validationFailed("Single-apply promotion ${promotion.name} can only be applied once per bill"), basis)
                }
            }
            promotion.scope == PromotionScope.ITEM_SPECIFIC && promotion.isMultiUse -> {
                if (sorted.count { it.promotionId == req.promotionId && it.orderItemId == req.orderItemId } > 1) {
                    throw promotionRefused(validationFailed("Promotion ${promotion.name} already applied to this item"), basis)
                }
            }
        }
    }

    /** What the VAT rows of one sale are computed from. */
    private data class VatBasis(
        val billId: Long,
        val items: List<OrderItemRecord>,
        val promotion: AppliedPromotions,
        val tipRecipient: TipRecipient,
        val tips: BigDecimal,
    )

    /**
     * The sale's VAT rows, grouped by the lines' VAT row in request order.
     *
     * THE per-key promotion split (PromotionGroupApportionment): item-specific deductions stay on their item's VAT
     * group; ALL bill-wide deductions, aggregated, are apportioned with a penny-exact largest-remainder split — per
     * RATE first (== per UST_SCHLUESSEL, matching the export), then across same-rate VAT rows by their own
     * post-item-deduction gross (two distinct VAT rows CAN share a rate; VatServiceImpl only enforces uniqueness on
     * vatClass). The shares sum to EXACTLY the bill-wide deduction at scale 2, so the signed brutto stays balanced
     * (Σ vatDetails == paidAmount, RA-1). The SAME function rebuilds this split from the stored bill_promotion rows
     * when the bill becomes an Ausgangsrechnung (BillToInvoiceMapper).
     *
     * Tip modelling keys off the bill's tip recipient (DSFinV-K TrinkgeldAG vs TrinkgeldAN), NOT the employee's role:
     *  - OWNER (TrinkgeldAG): the tip is taxable at the rate of the underlying supply (Anhang I p. 120 signs it in the
     *    19 % container), so it is distributed across the item VAT groups by OwnerTipApportionment — the SAME weights
     *    and penny-exact two-pass split `DsfinvkExportServiceImpl.apportionOwnerTip` exports and `BillToInvoiceMapper`
     *    takes back out of the Ausgangsrechnung. A zero price does not make the supply non-taxable, so the tip never
     *    lands in key 5 while there is an item whose rate it can follow.
     *  - EMPLOYEE (TrinkgeldAN): non-taxable and NOT turnover, so it gets no VAT row at all. It reaches the signature
     *    as ProcessDataBuilder's `nonTaxableExtra`, in the same 5th brutto slot the old 0% row occupied (E2E-2026-09-15
     *    N1).
     *  - An OWNER tip with no item weight to follow ([OwnerTipApportionment] answers null) keeps the single 0%/key-5
     *    "Nicht steuerbar" row ([zeroRateVat]).
     */
    private fun vatRowsOf(basis: VatBasis): List<NewBillVatDetail> {
        val vatById = vats.findAll().associateBy { it.id }
        val rateOf = { vatId: String -> checkNotNull(vatById[vatId]) { "VAT row $vatId vanished" }.vatRate.toBigDecimal() }
        val itemsByVat = basis.items.groupBy { it.vatId }
        val chargedGross = itemsByVat.mapValues { (_, group) -> group.sumOf { it.finalPrice.toBigDecimal() } }
        val itemDeductions = basis.promotion.itemDeductions
        val promotionSplit =
            PromotionGroupApportionment.split(
                basis =
                    PromotionGroupBasis(
                        chargedGross = chargedGross,
                        itemDeductions =
                            itemsByVat.mapValues { (_, group) ->
                                group.fold(BigDecimal.ZERO) { acc, item -> acc + (itemDeductions[item.id] ?: BigDecimal.ZERO) }
                            },
                        billWideDeduction = basis.promotion.total - itemDeductions.values.fold(BigDecimal.ZERO) { acc, v -> acc + v },
                        rateOf = rateOf,
                    ),
                tieBreaker = compareBy { it },
            )
        val vatToTotalPrice = promotionSplit.postPromotionGross

        val tipShares =
            if (basis.tipRecipient == TipRecipient.OWNER) {
                OwnerTipApportionment.split(
                    tip = basis.tips,
                    basis =
                        OwnerTipBasis(
                            postPromotionGross = vatToTotalPrice,
                            chargedGross = chargedGross,
                            itemCount = itemsByVat.mapValues { (_, group) -> BigDecimal(group.size) },
                            rateOf = rateOf,
                        ),
                    tieBreaker = compareBy { it },
                )
            } else {
                null
            }
        if (tipShares != null) {
            return vatToTotalPrice.map { (vatId, groupTotal) ->
                vatRow(basis.billId, groupTotal + (tipShares[vatId] ?: BigDecimal.ZERO), vatId, rateOf(vatId))
            }
        }
        val rows = vatToTotalPrice.map { (vatId, total) -> vatRow(basis.billId, total, vatId, rateOf(vatId)) }
        // An EMPLOYEE tip (TrinkgeldAN) is carried OUTSIDE the VAT breakdown and signed into the 5th brutto slot by
        // ProcessDataBuilder. An OWNER tip with no rate to follow keeps the 0%/key-5 row.
        if (basis.tipRecipient != TipRecipient.OWNER || basis.tips.compareTo(BigDecimal.ZERO) == 0) return rows
        val zero = zeroRateVat(vatById.values)
        return rows + vatRow(basis.billId, basis.tips, zero.id, zero.vatRate.toBigDecimal())
    }

    /**
     * The 0% ("Nicht steuerbar", UST_SCHLUESSEL 5) VAT row. The standard German setup seeds it (class "ZERO"/"C",
     * rate 0.0). Its only caller is an OWNER tip (TrinkgeldAG) with no item rate to follow.
     *
     * @throws PosException if no 0% VAT rate is configured — such a tip cannot be signed into an unbalanced Beleg, so
     *   the sale fails loudly rather than drop it.
     */
    private fun zeroRateVat(all: Collection<VatRecord>): VatRecord =
        all.firstOrNull { it.vatRate.toBigDecimal().compareTo(BigDecimal.ZERO) == 0 }
            ?: throw validationFailed(
                "No 0% (Nicht steuerbar) VAT rate configured; cannot represent an owner tip on a bill with no items",
            )

    /** One VAT row: [total] gross at the fractional [rate], net rounded HALF_UP to cents, VAT by subtraction. */
    private fun vatRow(
        billId: Long,
        total: BigDecimal,
        vatId: String,
        rate: BigDecimal,
    ): NewBillVatDetail {
        val net = total.divide(rate.add(BigDecimal.ONE), 2, RoundingMode.HALF_UP)
        return NewBillVatDetail(
            billId = billId,
            vatId = vatId,
            vatAmount = total.subtract(net).toDecimal(),
            netAmount = net.toDecimal(),
            totalAmount = total.toDecimal(),
        )
    }

    /**
     * The VAT-sum invariant: Σ VAT rows == paid amount − the non-taxable (EMPLOYEE) tip, which is deliberately NOT a
     * VAT row and is added back by ProcessDataBuilder.
     *
     * NOT merely a sanity check: NonTaxableTipCarrier keys on exactly this invariant to tell a post-change bill from a
     * pre-upgrade one (whose tip IS a 0% row). Weakening it — or adding a bill-creation path that skips it — mis-signs
     * those bills into WORM, where an imbalance is only ever a warning. BillTipNotAVatRowTest pins the coupling.
     */
    private fun requireVatSumBalances(
        rows: List<NewBillVatDetail>,
        paidAmount: BigDecimal,
        tipRecipient: TipRecipient,
        tips: BigDecimal,
    ) {
        val nonTaxableTip = if (tipRecipient == TipRecipient.EMPLOYEE) tips else BigDecimal.ZERO
        val vatSum = rows.fold(BigDecimal.ZERO) { sum, row -> sum + row.totalAmount.toBigDecimal() }
        val expectedVatTotal = paidAmount - nonTaxableTip
        if (vatSum.compareTo(expectedVatTotal) != 0) {
            throw validationFailed("Sum of VAT amounts ($vatSum) must equal paid amount minus non-taxable tip ($expectedVatTotal)")
        }
    }

    /**
     * After the sale's lines were PAID: completes [session] when none of its lines is OPEN any more, and returns the
     * card to announce after the commit — the completion card (the table's new status, naming [biller], never
     * training) or, while OPEN lines remain, the partial-payment card (OCCUPIED, naming the session's owner, with its
     * training flag), so the live open amount refreshes. A counter location (VOUCHER, QUICK_SALE) gets no card.
     */
    private fun sessionCardAfterSale(
        session: TableSessionRecord,
        biller: EmployeeRecord,
    ): NotificationDto.TableStatusUpdateDto? {
        val table = checkNotNull(tables.findById(session.tableId)) { "session ${session.id} points at missing table ${session.tableId}" }
        val counter = table.locationTypeId in COUNTER_LOCATIONS
        if (orderItems.bySession(session.id, ItemStatus.OPEN).isNotEmpty()) {
            // Partial payment: the bill is written but OPEN lines remain. The card names the session's owner, not
            // whoever billed part of it.
            return if (counter) null else cards.card(session.tableId, TableStatus.OCCUPIED, owner = session.employeeId, session = session.toCardRef())
        }
        val completed =
            try {
                lifecycle.complete(session.id)
            } catch (e: IllegalStateException) {
                // Session has open items or is already completed - not fatal
                if (e.message?.contains("open order items") != true) throw e
                logger.warn("BillServiceImpl.writeSale: session completion failed with open order items, continuing")
                return null
            }
        if (!completed.completed || counter) return null
        val freed = checkNotNull(tables.findById(completed.tableId)) { "table ${completed.tableId} vanished" }
        return cards.card(
            tableId = freed.id,
            status = freed.tableStatus,
            owner = biller.id,
            session = SessionCardRef(id = completed.id, startTime = completed.startTime, isTraining = false),
        )
    }

    /**
     * A refusal of one of the bill's requested promotions. On a Zahlartwechsel ([rebookBasis] set) the same
     * promotions were accepted at the original's close and are checked against that time, so a refusal now can only
     * mean the promotion was edited since the sale — reported as `BILL_REBOOK_PROMOTION_CHANGED` rather than as the
     * ordinary sale's refusal.
     */
    private fun promotionRefused(
        refusal: PosException,
        rebookBasis: RebookBasis?,
    ): PosException =
        if (rebookBasis == null) {
            refusal
        } else {
            PosException(
                PosErrorCode.BILL_REBOOK_PROMOTION_CHANGED,
                HttpStatusCode.Conflict,
                "A promotion changed since the sale; storno and bill again (${refusal.message})",
            )
        }

    /**
     * Debits and records one voucher redemption on [payment], in the bill's transaction. The balance is taken off
     * through [VoucherLedger.debit]'s compare-and-set (no row lock); a training bill ([isTraining]) records the
     * redemption but leaves the balance.
     */
    private fun redeemVoucher(
        payment: BookedPayment,
        dto: VoucherDto.RedeemVoucherRequestDto,
        isTraining: Boolean,
    ) {
        val voucher =
            if (dto.voucherSource == VoucherSourceType.INTERNAL) {
                voucherLedger.findByNumber(dto.voucherNumber)
                    ?: throw PosException(
                        PosErrorCode.VOUCHER_NOT_FOUND,
                        HttpStatusCode.NotFound,
                        "Voucher not found: ${dto.voucherNumber}",
                    )
            } else {
                null
            }

        val redeemAmount = toBigDecimal(dto.redeemedAmount)

        // Round-3 INV-F4: the voucher redemption is ONE event with two DB representations — the tender side
        // (Payment.amount, netted into UMS_BRUTTO / transactions_vat) and the Bonpos side (VoucherRedeem.redeemAmount,
        // emitted into lines.csv / lines_vat / businesscases). They are linked only by convention, so a request that
        // pairs a voucher payment of e.g. 20.00 with redeemedAmount=15.00 passes every bill guard (paid-total uses
        // Payment.amount only) yet splits the two export files. Reject the divergence here — this is the single choke
        // point billing routes through.
        if (redeemAmount.compareTo(payment.amount) != 0) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.UnprocessableEntity,
                "Voucher redeemedAmount ($redeemAmount) must equal the voucher payment amount " +
                    "(${payment.amount}) — they are two representations of ONE redemption (round-3 INV-F4)",
            )
        }

        // Skip voucher balance modification for training bills — training should not affect real voucher balances
        if (voucher != null && !isTraining) {
            val debit = voucherLedger.debit(voucher.id, redeemAmount.toDecimal())
            if (debit is VoucherDebit.Insufficient) {
                throw PosException(
                    PosErrorCode.PAYMENT_AMOUNT_INVALID,
                    HttpStatusCode.BadRequest,
                    "Insufficient voucher balance: remaining=${debit.remaining.toBigDecimal()}, requested=$redeemAmount",
                )
            }
        }

        voucherLedger.recordRedemption(
            NewVoucherRedeem(voucher?.id, payment.id, redeemAmount.toDecimal(), dto.voucherSource, dto.voucherNumber),
        )
    }

    /**
     * Issues the next bill number (RE-YYMMDD-SEQUENCE) on the caller's transaction and claims it in
     * [BillNumberTracker]. The caller releases it after the transaction ended (`BillNumberTracker.release`).
     *
     * Uniqueness comes from the counter row [BillNumberAllocator.next] increments for the rest of the transaction, not
     * from the tracker, which is an in-process second guard. The number is drawn ONCE: every draw advances the
     * counter, so drawing again after a refused reservation would skip a number for good. A refused reservation
     * therefore aborts the transaction instead — the rollback returns the drawn number too.
     */
    private fun generateAndReserveBillNumber(): String {
        val billNumber = numbers.next()
        if (!BillNumberTracker.reserve(billNumber)) {
            throw PosException(
                PosErrorCode.BILL_NUMBER_COLLISION,
                HttpStatusCode.Conflict,
                "Bill number $billNumber is already claimed by a pending transaction; retry the request",
            )
        }
        logger.info("BillServiceImpl.generateAndReserveBillNumber: reserved billNumber=$billNumber")
        return billNumber
    }

    // --- PosException helpers ---

    /**
     * The print's employee or bill does not exist. The response is unchanged: this was an unmapped
     * `EntityNotFoundException`, which StatusPages answers as 500 `INTERNAL_ERROR` with [INTERNAL_ERROR_DETAIL];
     * what is missing goes to the server log through the cause.
     */
    private fun printTargetMissing(what: String) =
        PosException(
            PosErrorCode.INTERNAL_ERROR,
            HttpStatusCode.InternalServerError,
            INTERNAL_ERROR_DETAIL,
            cause = IllegalStateException("$what not found for printing"),
        )

    private fun billNotFound(id: String) =
        PosException(
            PosErrorCode.BILL_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Bill with id=$id not found",
        )

    private fun billNotFoundByNumber(billNumber: String) =
        PosException(
            PosErrorCode.BILL_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Bill with number=$billNumber not found",
        )

    private fun billAlreadyDeleted(id: String) =
        PosException(
            PosErrorCode.BILL_ALREADY_DELETED,
            HttpStatusCode.Conflict,
            "Bill $id is already deleted",
        )

    private fun billAuthorizationDenied(msg: String) =
        PosException(
            PosErrorCode.BILL_AUTHORIZATION_DENIED,
            HttpStatusCode.Forbidden,
            msg,
        )

    private fun paymentTotalMismatch(
        expected: String,
        actual: String,
    ) = PosException(
        PosErrorCode.PAYMENT_TOTAL_MISMATCH,
        HttpStatusCode.BadRequest,
        "Payment total $actual does not match bill total $expected",
    )

    private fun employeeNotFound(employeeId: String) =
        PosException(
            PosErrorCode.EMPLOYEE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Employee not found: $employeeId",
        )

    private fun sessionNotFound(sessionId: Long) =
        PosException(
            PosErrorCode.TABLE_HAS_NO_SESSION,
            HttpStatusCode.NotFound,
            "TableSession not found: $sessionId",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )

    private companion object {
        /** Counter locations: their sale sends no table card (no seating to show). */
        val COUNTER_LOCATIONS = setOf(WellKnownLocationTypes.VOUCHER, WellKnownLocationTypes.QUICK_SALE)
    }
}

/**
 * Round-3 INV-F3: when the promotion cap engages (Σ deductions > billAmount), scale the per-row deductions
 * [amounts] proportionally so their Σ equals the capped total [cap] EXACTLY at scale 2. The last row absorbs the
 * rounding remainder, so the audit rows (which the DSFinV-K export turns into Rabatt lines) stay reconciled with the
 * capped `bill.promotionAmount` (which drives UMS_BRUTTO). Returns the scaled amounts in order; the caller supplies
 * the pre-cap sum as [uncappedTotal]. Returns [amounts] unchanged when [uncappedTotal] is zero or [amounts] is empty.
 */
@TestOnlyApi
fun scaleDeductionsToCap(
    amounts: List<BigDecimal>,
    cap: BigDecimal,
    uncappedTotal: BigDecimal,
): List<BigDecimal> {
    if (amounts.isEmpty() || uncappedTotal.signum() == 0) return amounts
    val scale = cap.divide(uncappedTotal, 10, RoundingMode.HALF_UP)
    var remaining = cap
    return amounts.mapIndexed { i, amount ->
        val capped =
            if (i == amounts.lastIndex) {
                remaining.setScale(2, RoundingMode.HALF_UP)
            } else {
                (amount * scale).setScale(2, RoundingMode.HALF_UP)
            }
        remaining -= capped
        capped
    }
}

/** The detail StatusPages sends for an unmapped exception, kept for the not-found cases that used to be one. */
private const val INTERNAL_ERROR_DETAIL = "See server logs with traceId."
