/**
 * Implementation of Voucher service with business logic.
 *
 * Provides business operations for Voucher management including
 * validation, data transformation, redemption processing, and coordination
 * with repository layer. Handles gift voucher and store credit functionality.
 *
 * Throws [PosException] on errors; routes catch via StatusPages.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.voucher.data.service

import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.NotFoundException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.decodeFromJsonElement
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.voucher.VoucherInvalidationSource
import org.example.project.core.domain.enums.voucher.VoucherStatus
import org.example.project.core.domain.models.setup.VoucherConfig
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.domain.models.NewOrderItem
import org.example.project.features.order.domain.models.OrderCreateCall
import org.example.project.features.order.domain.models.PreparedOrder
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.order.domain.service.OrderService
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.features.table.data.service.TableSessionLifecycle
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.voucher.domain.models.NewVoucher
import org.example.project.features.voucher.domain.models.VoucherRecord
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.voucher.domain.service.VoucherLedger
import org.example.project.features.voucher.domain.service.VoucherService
import org.example.project.features.voucher.mapper.toDto
import org.example.project.features.voucher.mapper.toResponse
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.config.VatMappingUtil
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.errorHandling.RetryConfig
import org.example.project.utils.errorHandling.withRetryThrows
import org.example.project.utils.formatter.toBigDecimal
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.log.AuditEntityRef
import org.example.project.utils.resolveTargetEmployeeId
import org.example.project.utils.toBigDecimal
import org.example.project.utils.toDecimal
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.util.UUID

/**
 * Implementation of VoucherService.
 */
class VoucherServiceImpl(
    private val repository: VoucherRepository,
    private val redemptions: VoucherRedeemRepository,
    private val employees: EmployeeRepository,
    private val tx: Transactor,
    private val billService: BillService,
    private val orderService: OrderService,
    private val lifecycle: TableSessionLifecycle,
    private val tables: RTableRepository,
    private val sessions: TableSessionRepository,
    private val configManager: IShopConfigurationManager,
    private val numbers: VoucherNumberAllocator,
    private val products: ProductRepository,
    private val auditor: OperationAuditor,
    private val orderItems: OrderItemRepository,
    private val voucherLedger: VoucherLedger,
    private val vats: VatRepository,
) : VoucherService {
    private val logger = LoggerFactory.getLogger(VoucherServiceImpl::class.java)

    override suspend fun getActiveVouchers(
        limit: Int?,
        offset: Int,
    ): List<VoucherDto.VoucherResponseDto> {
        val currency = configManager.getDefaultCurrency()
        return tx.run { repository.active(limit, offset).toResponses(currency) }
    }

    override suspend fun searchVouchersByNumber(
        searchTerm: String,
        limit: Int?,
        offset: Int,
    ): List<VoucherDto.VoucherResponseDto> {
        if (searchTerm.isBlank()) throw validationFailed("searchTerm is required")
        val currency = configManager.getDefaultCurrency()
        return tx.run { repository.searchByNumber(searchTerm, limit, offset).toResponses(currency) }
    }

    override suspend fun createVoucher(
        employeeId: String,
        deviceId: String,
        request: VoucherDto.CreateVoucherRequestDto,
        actorCapabilities: Set<Capability>,
    ): VoucherDto.VoucherResponseDto {
        // Validate request
        try {
            request.validate()
        } catch (e: IllegalArgumentException) {
            throw validationFailed(e.message ?: "Invalid request")
        }

        val currency = configManager.getDefaultCurrency()

        // The audit wraps the whole sale and the retries sit inside it, around the database work only: a conflict a
        // retry resolves leaves no FAILED row (real-TSE QA rt14), and nothing that happens after a commit (the bill's or
        // the order's TSE signing, the voucher row that follows a signed bill) is ever run a second time by a retry.
        return auditor.audited(
            AuditSpec(
                context = "createVoucher",
                employeeId = employeeId,
                operation = "CREATE_VOUCHER",
                entityType = "VOUCHER",
                deviceId = deviceId,
                auditEntity = { AuditEntityRef(id = it.id.toString(), name = it.voucherNumber) },
            ),
        ) {
            sellVoucher(employeeId, deviceId, request, actorCapabilities, currency)
        }
    }

    /**
     * One voucher sale: the seller, a reserved number, the feature gate, the `VOU` article, then the counter or
     * table-session flow. The number goes back to the tracker in `finally`, whatever the outcome (on success the
     * voucher row now carries it, so the next count moves past it).
     */
    @Suppress("LongParameterList")
    private suspend fun sellVoucher(
        employeeId: String,
        deviceId: String,
        request: VoucherDto.CreateVoucherRequestDto,
        actorCapabilities: Set<Capability>,
        currency: String,
    ): VoucherDto.VoucherResponseDto {
        val employeeUuid = UUID.fromString(employeeId)
        val employee =
            tx.run {
                employees.getEmployeeById(employeeUuid)
                    ?: throw sellerMissing(employeeUuid)
            }

        val voucherNumber = numbers.reserve()
        try {
            val voucherValue = toBigDecimal(request.originalValue)

            requireVoucherFeatureEnabled()

            val voucherProduct = tx.run { products.findByNumber("VOU") } ?: throw NotFoundException("VOUCHER product not found")

            val sessionId = request.sessionId
            return if (sessionId == null) {
                // COUNTER SALE MODE: no table session — open one on the virtual VOUCHER table and settle
                // immediately through BillService.createBill, which owns its own retryable transaction and
                // performs the TSE signing outside it.
                createCounterVoucher(
                    employee = employee,
                    voucherNumber = voucherNumber,
                    voucherValue = voucherValue,
                    voucherProduct = voucherProduct,
                    request = request,
                    deviceId = deviceId,
                    currency = currency,
                )
            } else {
                // TABLE SESSION MODE: Add to existing session
                createTableSessionVoucher(
                    employee = employee,
                    sessionId = sessionId,
                    voucherNumber = voucherNumber,
                    voucherValue = voucherValue,
                    voucherProduct = voucherProduct,
                    deviceId = deviceId,
                    currency = currency,
                    actorCapabilities = actorCapabilities,
                )
            }
        } finally {
            numbers.release(voucherNumber)
        }
    }

    /**
     * Creates and immediately settles a voucher sold over the counter (no table session).
     *
     * Replaces the former two-step quick-sale flow (`startQuickSaleTse` → TSE StartTransaction →
     * `createQuickSaleBill` → TSE FinishTransaction). That flow was the ONLY caller of the TSE
     * two-step API in the whole system, and therefore the only way a Vorgang could be aborted
     * after Transaktionsbeginn — the `AVBelegabbruch` case of DSFinV-K Anhang B p. 46
     * ("alle Vorgänge, die nach Transaktionsbeginn abgebrochen werden"), which the DSFinV-K
     * export had no producer for. Settling through [BillService.createBill] signs the Beleg with
     * the atomic quickSign (StartTransaction + FinishTransaction in one WormAPI sequence), so no
     * transaction can ever be left open by this path.
     *
     * The fiscal shape is deliberately unchanged from the old flow: the voucher line is attached
     * straight to the session with `order = null`, so the sale emits exactly ONE Kassenbeleg-V1
     * Vorgang and no `AVBestellung` — routing it through [OrderService.createOrder] would have
     * added a second, spurious TSE transaction per voucher.
     *
     * Three steps: the session and the line in one transaction; the bill (and its TSE signature) outside any;
     * then the voucher row. Once the bill is signed the sale has happened, so the voucher row is written under
     * [NonCancellable]: a caller that goes away at that moment (the till's request cancelled) must not leave a
     * signed, paid Beleg without the voucher it sold. When `createBill` throws (a cancellation included), the
     * failure is rethrown after [settleAfterFailedBill]: a bill that had already committed (the throw came during
     * or after its signing) still gets its voucher row; otherwise the session is ended.
     */
    @Suppress("LongParameterList")
    private suspend fun createCounterVoucher(
        employee: EmployeeRecord,
        voucherNumber: String,
        voucherValue: BigDecimal,
        voucherProduct: ProductRecord,
        request: VoucherDto.CreateVoucherRequestDto,
        deviceId: String,
        currency: String,
    ): VoucherDto.VoucherResponseDto {
        // Read before the transaction: Transactor.run blocks must not suspend. A failed read falls back as the
        // suspend VatMappingUtil.determineVat does: JsonNull does not parse, so the overload takes its fallback class.
        val vatMapping =
            try {
                configManager.getVatMapping()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to read the VAT mapping for the voucher line, using the fallback class", e)
                JsonNull
            }

        // 1. Resolve (or open) the session on the virtual VOUCHER table and attach the line.
        val (sessionId, orderItemId) =
            withRetryThrows(operationName = "Create quick sale voucher", config = RetryConfig.AGGRESSIVE) {
                tx.run(write = true) {
                    attachCounterLine(employee, voucherNumber, voucherValue, voucherProduct, vatMapping)
                }
            }

        // 2. Settle through the normal bill path — atomic quickSign, session completion, Z-Bon
        // attribution and DSFinV-K export all behave exactly as for a table bill.
        //
        // The tip rides on the bill exactly as a table bill's does: `tips` on the bill, and the one
        // payment covers value + tip (createBill checks payments == billAmount − promotions + tips).
        // It used to be dropped here while the till's dialog showed and collected value + tip, so
        // the drawer came up over by the tip at the cash count and no bill recorded it (T5-3).
        val tip = request.tipAmount?.toBigDecimalOrNull() ?: BigDecimal.ZERO
        val bill =
            try {
                billService.createBill(
                    employeeId = employee.id.toString(),
                    deviceId = deviceId,
                    request =
                        BillDto.CreateBillRequestDto(
                            tableSessionId = sessionId,
                            orderItems = listOf(orderItemId),
                            billAmount = voucherValue.toDecimalString(),
                            tips = tip.toDecimalString(),
                            payments =
                                listOf(
                                    PaymentDto.PaymentRequest(
                                        amount = (voucherValue + tip).toDecimalString(),
                                        paymentTypeId = request.paymentTypeId!!,
                                    ),
                                ),
                            voucherRedeem = emptyList(),
                        ),
                )
            } catch (e: Exception) {
                settleAfterFailedBill(sessionId, orderItemId, voucherNumber, voucherValue, e)
                throw e
            }

        // 3. The bill is signed: the voucher row must follow it, cancelled or not.
        val voucher =
            withContext(NonCancellable) {
                // Retries the insert alone, never the bill.
                withRetryThrows(operationName = "Record quick sale voucher", config = RetryConfig.AGGRESSIVE) {
                    tx.run(write = true) {
                        storedResponse(insertVoucher(voucherNumber, orderItemId, voucherValue), tableSessionId = null, currency = currency)
                    }
                }
            }

        logger.info("VoucherServiceImpl.createCounterVoucher: bill created successfully billId=${bill.billId}")

        // The till prints the customer's receipt from this bill (F38) — without it the sale is
        // signed and booked but the cashier has nothing to hand over.
        return voucher.copy(billId = bill.billId)
    }

    /**
     * The clean-up when [BillService.createBill] threw ([failure], a cancellation included), under [NonCancellable].
     *
     * `createBill` commits the bill before it signs it with the TSE and re-reads it afterwards, so it can throw with
     * the bill already committed: a cancellation or a database failure during or after the signing. Whether it did
     * is read from the line itself (its `bill_id` is set when the bill that paid it committed). A paid line gets its
     * voucher row, exactly as on success, and its session stays as the bill left it. An unpaid line's session is
     * ended, so the virtual VOUCHER table is not left holding an OPEN item that would attach itself to the next sale.
     * The caller rethrows [failure] either way; a failure of this clean-up is added to it as suppressed. The line and the
     * session are read as records and the session is ended through [TableSessionLifecycle.end] ([endFailedSession]).
     */
    private suspend fun settleAfterFailedBill(
        sessionId: Long,
        orderItemId: Long,
        voucherNumber: String,
        voucherValue: BigDecimal,
        failure: Exception,
    ) {
        withContext(NonCancellable) {
            try {
                tx.run(write = true) {
                    if (orderItems.findById(orderItemId)?.billId != null) {
                        insertVoucher(voucherNumber, orderItemId, voucherValue)
                        logger.warn("Counter voucher $voucherNumber recorded: its bill committed before createBill failed", failure)
                    } else {
                        endFailedSession(sessionId)
                    }
                }
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
        }
    }

    /**
     * Ends session [sessionId] of a counter sale whose bill failed, under its table's row lock (TABLE before SESSION):
     * completed, ended now, noted, and its table freed when it still points at it or is OCCUPIED
     * ([TableSessionLifecycle.end]). Nothing to do when the session is unknown. Runs on the caller's transaction.
     */
    private fun endFailedSession(sessionId: Long) {
        val session = sessions.findById(sessionId) ?: return
        tables.lockRow(session.tableId)
        lifecycle.end(sessionId, "Counter voucher sale failed")
    }

    /**
     * Opens (or reuses) the session on the virtual VOUCHER table and attaches the voucher line to it directly,
     * with no parent order (see [createCounterVoucher]); returns the session id and the line id. Runs on the
     * caller's transaction, on records and shared SQL: the table's row lock first (TABLE before SESSION), then
     * [TableSessionLifecycle.getOrCreate], the session typed after the table's location type, and the line through
     * [OrderItemRepository].
     */
    private fun attachCounterLine(
        employee: EmployeeRecord,
        voucherNumber: String,
        voucherValue: BigDecimal,
        voucherProduct: ProductRecord,
        vatMapping: JsonElement,
    ): Pair<Long, Long> {
        val table =
            tables.firstByLocationType(WellKnownLocationTypes.VOUCHER)
                ?: throw PosException(
                    PosErrorCode.INTERNAL_ERROR,
                    HttpStatusCode.NotFound,
                    "VOUCHER virtual table not found. Ensure initializeDefaults has been called.",
                )

        tables.lockRow(table.id)
        val sessionId = lifecycle.getOrCreate(table, employee).second.id
        sessions.setSessionType(sessionId, table.locationTypeName)

        // The line's VAT class is the one the shop's mapping gives a VOUCHER article eaten in (a
        // Mehrzweckgutschein is taxed at redemption, not at issue): the same lookup the suspend
        // VatMappingUtil.determineVat makes, on the mapping read before this transaction.
        val vat = VatMappingUtil.determineVat(voucherProduct.productType, false, false, vatMapping, vats::findById)

        // Money leaves the price computation at 2dp, in parity with the order path
        // (OrderServiceImpl.kt:397), so the VAT split, the signed processData buckets and the
        // printed Beleg agree to the cent.
        val orderItemId =
            orderItems.insert(
                NewOrderItem(
                    orderId = null,
                    sessionId = sessionId,
                    productId = voucherProduct.id,
                    unitPrice = voucherValue.toDecimal(),
                    finalPrice = voucherValue.setScale(2, java.math.RoundingMode.HALF_UP).toDecimal(),
                    vatId = vat.id,
                    discount = BigDecimal.ONE.toDecimal(),
                    customPrice = true,
                    takeAway = false,
                    sideNotes = "VOUCHER: $voucherNumber",
                ),
            )

        return Pair(sessionId, orderItemId)
    }

    /**
     * Creates a voucher for an existing table session.
     *
     * The order line and the voucher row commit together or not at all: [OrderService.createInTransaction] and the
     * voucher insert run in one REPEATABLE_READ write transaction (the order create's isolation), audited as the
     * nested `CREATE_ORDER` it is. The order's settings and the order-number seed are read before it
     * ([OrderService.prepareSettings]); a serialization failure retries those two and nothing else. Everything outside
     * the database runs once, after the retried commit ([OrderService.completeCreated]): the AVBestellung signing, the
     * table notification and the kitchen ticket. A voucher insert that fails therefore leaves no order line, no
     * signature, no notification and no ticket, and a failure after the commit never replays the sale.
     *
     * When FAIL mode rejects the signing, the committed order is cancelled; its voucher is then invalidated under
     * [NonCancellable] before the 503 is rethrown, so the cancelled sale leaves nothing redeemable.
     */
    @Suppress("LongParameterList")
    private suspend fun createTableSessionVoucher(
        employee: EmployeeRecord,
        sessionId: Long,
        voucherNumber: String,
        voucherValue: BigDecimal,
        voucherProduct: ProductRecord,
        deviceId: String,
        currency: String,
        actorCapabilities: Set<Capability>,
    ): VoucherDto.VoucherResponseDto {
        val call =
            OrderCreateCall(
                request =
                    OrderDto.CreateOrderRequestDto(
                        tableInfoId = sessionId,
                        orderItems =
                            listOf(
                                OrderItemDto.CreateOrderItemRequestDto(
                                    productId = voucherProduct.id,
                                    unitPrice = voucherValue.toDecimalString(),
                                    sideNotes = "VOUCHER: $voucherNumber",
                                    customPrice = true,
                                ),
                            ),
                    ),
                employeeId = employee.id.toString(),
                deviceId = deviceId,
                actorCapabilities = actorCapabilities,
                allowVoucherProduct = true,
            )
        // Audited as the order it is, outside the retries (as createOrder audits itself); the retries cover the
        // settings and the transaction only, and the post-commit half runs once, after them.
        val (prepared, voucher) =
            auditor.audited(
                AuditSpec<Pair<PreparedOrder, VoucherDto.VoucherResponseDto>>(
                    context = "createOrder(employeeId=${call.employeeId})",
                    employeeId = call.employeeId,
                    operation = "CREATE_ORDER",
                    entityType = "ORDER",
                    deviceId = deviceId,
                    auditEntity = { AuditEntityRef(id = it.first.orderId.toString(), name = it.first.orderNumber) },
                ),
            ) {
                withRetryThrows(operationName = "Create table session voucher", config = RetryConfig.AGGRESSIVE) {
                    val settings = orderService.prepareSettings()
                    tx.run(write = true, isolation = Isolation.REPEATABLE_READ) {
                        val prepared = orderService.createInTransaction(call, settings)
                        val orderItemId = soldLine(prepared)
                        val stored = insertVoucher(voucherNumber, orderItemId, voucherValue)
                        prepared to storedResponse(stored, tableSessionId = sessionId, currency = currency)
                    }
                }
            }

        completeSale(prepared, voucher.id)

        logger.info("VoucherServiceImpl.createTableSessionVoucher: voucher $voucherNumber added to sessionId=$sessionId")
        return voucher
    }

    /**
     * The committed sale's post-commit half, run once: [OrderService.completeCreated]. When FAIL mode cancelled the
     * order (503 `TSE_SIGNING_FAILED`, thrown, or attached as suppressed to the caller's cancellation when the caller
     * was cancelled meanwhile), voucher [voucherId] is invalidated under [NonCancellable] and the failure rethrown; a
     * failure of that invalidation is attached to it as suppressed, never put in its place.
     */
    private suspend fun completeSale(
        prepared: PreparedOrder,
        voucherId: Long,
    ) {
        try {
            orderService.completeCreated(prepared)
        } catch (e: Exception) {
            if (cancelledByFailMode(e)) {
                withContext(NonCancellable) {
                    try {
                        tx.run(write = true) {
                            voucherLedger.invalidateIfUnused(voucherId, "TSE signing failed", VoucherInvalidationSource.ORDER_CANCELLED)
                        }
                    } catch (cleanup: Exception) {
                        e.addSuppressed(cleanup)
                    }
                }
            }
            throw e
        }
    }

    /** Whether [failure] is, or carries as suppressed on its cause chain, FAIL mode's 503 `TSE_SIGNING_FAILED`. */
    private fun cancelledByFailMode(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause }
            .flatMap { sequenceOf(it) + it.suppressed.asSequence() }
            .any { it is PosException && it.code == PosErrorCode.TSE_SIGNING_FAILED }

    /** The one line the voucher sale's order wrote. */
    private fun soldLine(prepared: PreparedOrder): Long {
        val lines = prepared.response.orderItems
        if (lines.size != 1) {
            throw IllegalArgumentException("Error starting voucher: ${lines.size} is not equal to 1")
        }
        return lines.single().orderItemIds.first()
    }

    /**
     * Inserts the voucher [voucherNumber] sold on [orderItemId] and returns it as stored; refuses a number already
     * taken. On the caller's transaction.
     */
    private fun insertVoucher(
        voucherNumber: String,
        orderItemId: Long,
        voucherValue: BigDecimal,
    ): VoucherRecord {
        if (repository.findByNumber(voucherNumber) != null) {
            throw IllegalArgumentException("Voucher number already exists: $voucherNumber")
        }
        return repository.create(NewVoucher(voucherNumber = voucherNumber, orderItemId = orderItemId, originalValue = voucherValue.toDecimal()))
    }

    override suspend fun getVoucherStatistics(employeeId: String?): VoucherDto.VoucherStatisticsDto {
        val currency = configManager.getDefaultCurrency()
        return tx.run { repository.statistics().toDto(currency = currency) }
    }

    override suspend fun getVoucherRedemptionHistory(voucherNumber: String): VoucherDto.VoucherRedemptionHistoryDto {
        if (voucherNumber.isBlank()) throw validationFailed("voucherNumber is required")
        val currency = configManager.getDefaultCurrency()
        return tx.run {
            val voucher = repository.findByNumber(voucherNumber) ?: throw voucherNotFoundByNumber(voucherNumber)
            val rows = redemptions.history(voucher.id)
            val numbers = employees.employeeNumbersByIds(rows.map { it.employeeId }.toSet())

            // `remainingValueAfter` is the balance left AFTER each redemption, so it has to be
            // accumulated oldest-first from originalValue. The repository returns newest first,
            // hence the reversal.
            //
            // It must NOT be derived from `voucher.remainingValue`: that is the *current* balance
            // and is constant across the loop, so every entry came out wrong — on a 50.00 voucher
            // redeemed 20.00 then 10.00 it reported 40.00 and 30.00 where the true running balance
            // is 30.00 and 20.00.
            var running = voucher.originalValue
            val balanceAfter =
                rows.asReversed().associate { row ->
                    running -= row.redeemAmount
                    row.id to running
                }

            VoucherDto.VoucherRedemptionHistoryDto(
                voucherId = voucher.id,
                voucherNumber = voucher.voucherNumber,
                redemptions =
                    rows.map { row ->
                        VoucherDto.VoucherRedemptionEntryDto(
                            redemptionId = row.id,
                            redeemedAmount = row.redeemAmount.toBigDecimal().toString(),
                            redeemedAt = row.redeemedAt.toString(),
                            billNumber = row.billNumber,
                            employeeNumber = numbers.getValue(row.employeeId),
                            remainingValueAfter = balanceAfter.getValue(row.id).toBigDecimal().toDecimalString(),
                        )
                    },
                currency = currency,
            )
        }
    }

    override suspend fun validateVoucher(request: VoucherDto.ValidateVoucherRequestDto): VoucherDto.ValidateVoucherResponseDto {
        try {
            request.validate()
        } catch (e: IllegalArgumentException) {
            throw validationFailed(e.message ?: "Invalid request")
        }

        return tx.run {
            val voucher =
                repository.findByNumber(request.voucherNumber)
                    ?: throw voucherNotFoundByNumber(request.voucherNumber)

            val remainingValue = voucher.remainingValue.toBigDecimal()
            val originalValue = voucher.originalValue.toBigDecimal()
            val isFullyRedeemed = voucher.isFullyRedeemed
            val isInvalidated = voucher.status == VoucherStatus.INVALIDATED

            val requestedAmount = request.requestedAmount?.let { BigDecimal(it) }
            val canRedeemRequested =
                requestedAmount?.let {
                    it <= remainingValue && !isFullyRedeemed && !isInvalidated
                } ?: true

            val validationMessage =
                when {
                    isInvalidated -> "Voucher has been invalidated"
                    isFullyRedeemed -> "Voucher is fully redeemed"
                    remainingValue <= BigDecimal.ZERO -> "Voucher has no remaining balance"
                    requestedAmount != null && requestedAmount > remainingValue -> "Requested amount exceeds remaining balance"
                    else -> "Voucher is valid and available for redemption"
                }

            VoucherDto.ValidateVoucherResponseDto(
                isValid = !isFullyRedeemed && !isInvalidated && remainingValue > BigDecimal.ZERO,
                voucherNumber = voucher.voucherNumber,
                isActive = !isFullyRedeemed && !isInvalidated,
                remainingValue = remainingValue.toString(),
                originalValue = originalValue.toString(),
                canRedeemRequested = canRedeemRequested,
                validationMessage = validationMessage,
                expiryDate = null,
            )
        }
    }

    override suspend fun getVouchersCreatedInRange(
        startDate: String,
        endDate: String,
        employeeId: String?,
        filterEmployeeId: String?,
        seesEveryone: Boolean,
    ): List<VoucherDto.VoucherResponseDto> {
        val start = parseDateTime(startDate, "startDate")
        val end = parseDateTime(endDate, "endDate")
        val currency = configManager.getDefaultCurrency()

        return tx.run {
            val target = targetEmployeeId(employeeId, filterEmployeeId, seesEveryone)
            // The target is already resolved: null for "everyone", a specific employee otherwise.
            // Re-deriving the same decision from that employee's ROLE second-guessed it — and got it
            // backwards for anyone whose role outranks their capabilities.
            repository
                .createdBetween(start, end)
                .filter { target == null || it.employeeId == target }
                .toResponses(currency)
        }
    }

    override suspend fun getVouchersRedeemedInRange(
        startDate: String,
        endDate: String,
        employeeId: String?,
        filterEmployeeId: String?,
        seesEveryone: Boolean,
    ): List<VoucherDto.VoucherRedemptionSummaryDto> {
        val start = parseDateTime(startDate, "startDate")
        val end = parseDateTime(endDate, "endDate")
        val currency = configManager.getDefaultCurrency()

        return tx.run {
            val target = targetEmployeeId(employeeId, filterEmployeeId, seesEveryone)
            val rows = redemptions.redeemedBetween(start, end).filter { target == null || it.employeeId == target }
            val numbers = employees.employeeNumbersByIds(rows.map { it.employeeId }.toSet())
            rows.map { row ->
                VoucherDto.VoucherRedemptionSummaryDto(
                    voucherNumber = row.voucherNumber,
                    originalValue = row.originalValue?.toBigDecimal()?.toString() ?: "0.00",
                    redeemedAmount = row.redeemAmount.toBigDecimal().toString(),
                    remainingValue = row.remainingValue?.toBigDecimal()?.toString() ?: "0.00",
                    redeemedAt = row.redeemedAt.toString(),
                    redeemedBy = numbers.getValue(row.employeeId),
                    billNumber = row.billNumber,
                    currency = currency,
                    reversedByBillNumber = row.reversedByBillNumber,
                    reversalReason = row.reversalReason?.let(StornoReason::valueOf),
                )
            }
        }
    }

    /** Whose rows the caller sees: one employee's id, or null for everyone. Runs on the caller's transaction. */
    private fun targetEmployeeId(
        employeeId: String?,
        filterEmployeeId: String?,
        seesEveryone: Boolean,
    ): UUID? = resolveTargetEmployeeId(employeeId ?: "", filterEmployeeId, seesEveryone) { employees.getEmployeeById(it) != null }

    /** The responses for [this] list, with every issuing employee's number from one lookup. */
    private fun List<VoucherRecord>.toResponses(
        currency: String,
        tableSessionId: Long? = null,
    ): List<VoucherDto.VoucherResponseDto> {
        val numbers = employees.employeeNumbersByIds(mapNotNull { it.employeeId }.toSet())
        return map { it.toResponse(it.employeeId?.let(numbers::get), tableSessionId, currency) }
    }

    /** The response for the just-inserted [stored] voucher, with its issuer's number; on the caller's transaction. */
    private fun storedResponse(
        stored: VoucherRecord,
        tableSessionId: Long?,
        currency: String,
    ): VoucherDto.VoucherResponseDto = listOf(stored).toResponses(currency, tableSessionId).single()

    private fun voucherNotFoundByNumber(num: String) =
        PosException(
            PosErrorCode.VOUCHER_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Voucher with number=$num not found",
        )

    /**
     * The selling employee does not exist. The response is unchanged: this was an unmapped
     * `EntityNotFoundException`, which StatusPages answers as 500 `INTERNAL_ERROR` with [INTERNAL_ERROR_DETAIL];
     * the missing id goes to the server log through the cause.
     */
    private fun sellerMissing(employeeId: UUID) =
        PosException(
            PosErrorCode.INTERNAL_ERROR,
            HttpStatusCode.InternalServerError,
            INTERNAL_ERROR_DETAIL,
            cause = IllegalStateException("Employee $employeeId not found"),
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )

    private fun parseDateTime(
        value: String,
        field: String,
    ): LocalDateTime =
        try {
            LocalDateTime.parse(value)
        } catch (e: Exception) {
            throw validationFailed("$field is not a valid ISO-8601 date-time: $value")
        }

    /**
     * Refuses a voucher sale while the voucher feature is switched off.
     *
     * Enabling `VOUCHER_CONFIG` is what seeds the voucher category, the `VOU` product and the
     * `GUTSCHEIN` payment type, so a disabled shop reached the product lookup below and failed with
     * "VOUCHER product not found" - the symptom, not the cause, and as a 500 rather than something
     * the operator could act on.
     *
     * Only a *definite* `enabled == false` blocks the sale. A missing or unparseable config falls
     * through to the previous behaviour on purpose: an older install that was set up by hand may
     * have a working `VOU` product without the config key, and this guard must not take voucher
     * sales away from a shop that has them working today.
     */
    private suspend fun requireVoucherFeatureEnabled() {
        val enabled =
            runCatching {
                voucherConfigJson.decodeFromJsonElement<VoucherConfig>(configManager.getVoucherConfig()).enabled
            }.getOrNull()
        if (enabled == false) {
            throw PosException(
                PosErrorCode.VOUCHER_FEATURE_DISABLED,
                HttpStatusCode.Conflict,
                "The voucher feature is not enabled for this shop - switch it on in the shop configuration first",
            )
        }
    }

    private val voucherConfigJson = Json { ignoreUnknownKeys = true }
}

/** The detail StatusPages sends for an unmapped exception, kept for the not-found cases that used to be one. */
private const val INTERNAL_ERROR_DETAIL = "See server logs with traceId."
