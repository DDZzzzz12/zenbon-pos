/**
 * Implementation of OrderService with business logic.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Migrated from Result<T, Error> in Stage B Batch 2.
 */
package org.example.project.features.order.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import org.example.project.core.auth.PriceAuthority
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.rotation.RotationDto
import org.example.project.core.domain.dto.setup.ShopHeaderData
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.setup.Language
import org.example.project.core.domain.enums.tse.ProcessType
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.core.utils.formatLocalDateTime
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.bill.domain.service.SaleSigningKind
import org.example.project.features.bill.domain.service.SaleSigningRequest
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.domain.KitchenTicketWaiter
import org.example.project.features.order.domain.models.NewItemExtra
import org.example.project.features.order.domain.models.NewOrderItem
import org.example.project.features.order.domain.models.OrderCreateCall
import org.example.project.features.order.domain.models.OrderCreateSettings
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.order.domain.models.OrderPrintJob
import org.example.project.features.order.domain.models.OrderRecord
import org.example.project.features.order.domain.models.PreparedOrder
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.features.order.domain.service.OrderService
import org.example.project.features.order.mapper.OrderLineExtraView
import org.example.project.features.order.mapper.OrderLineView
import org.example.project.features.order.mapper.OrderResponses
import org.example.project.features.order.mapper.toGroupedOrderItemResponseDto
import org.example.project.features.order.mapper.toLineView
import org.example.project.features.order.mapper.toOrderResponseDto
import org.example.project.features.payment.domain.models.VatRecord
import org.example.project.features.pfand.domain.repository.PfandTypeRepository
import org.example.project.features.printer.domain.models.PrinterLocationRecord
import org.example.project.features.printer.domain.repository.PrinterLocationRepository
import org.example.project.features.printer.domain.service.PrinterService
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.features.setup.domain.service.ShopInfoService
import org.example.project.features.table.data.service.TableSessionLifecycle
import org.example.project.features.table.domain.models.TableSessionRecord
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.table.domain.service.OwnerDecision
import org.example.project.features.table.domain.service.OwnerRequest
import org.example.project.features.table.domain.service.TableSessionOwnerPolicy
import org.example.project.features.table.mapper.TableStatusCards
import org.example.project.features.table.mapper.toCardRef
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.terminal.domain.requireSigningTerminal
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.builder.ProcessDataBuilder
import org.example.project.utils.config.VatMappingUtil
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.errorHandling.RetryConfig
import org.example.project.utils.errorHandling.withRetryThrows
import org.example.project.utils.formatter.toBigDecimal
import org.example.project.utils.log.AuditEntityRef
import org.example.project.utils.toBigDecimal
import org.example.project.utils.toDecimal
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import kotlin.time.ExperimentalTime

/**
 * Orders on `:platform-db`. [createOrder] is [prepareSettings] (the shop settings and the order-number seed, before
 * any transaction), [createInTransaction] (every write, in one REPEATABLE_READ write transaction retried on a
 * serialization failure) and [completeCreated] (the table card, the rotation publish, the TSE signing and the
 * printing, after the commit). Nothing outside the database runs inside a transaction.
 */
@Suppress("LongParameterList")
class OrderServiceImpl(
    private val repository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val saleSigning: SaleSigningGateway,
    private val printerService: PrinterService,
    private val terminalRepository: TerminalRepository,
    private val shopInfoService: ShopInfoService,
    private val configManager: IShopConfigurationManager,
    private val choiceGroupRepository: ChoiceGroupRepository,
    private val productChoiceGroupRepository: ProductChoiceGroupRepository,
    private val productExtrasRepository: ProductExtrasRepository,
    private val ownerPolicy: TableSessionOwnerPolicy,
    private val printerLocationRepository: PrinterLocationRepository,
    private val tx: Transactor,
    private val tables: RTableRepository,
    private val employees: EmployeeRepository,
    private val orderResponses: OrderResponses,
    private val numbers: OrderNumberAllocator,
    private val sessions: TableSessionRepository,
    private val lifecycle: TableSessionLifecycle,
    private val products: ProductRepository,
    private val vats: VatRepository,
    private val pfandTypes: PfandTypeRepository,
    private val auditor: OperationAuditor,
) : OrderService {
    private val logger = LoggerFactory.getLogger(OrderServiceImpl::class.java)

    // Detached scope so kitchen/bar printing doesn't block order creation.
    // SupervisorJob keeps one failing print from cancelling siblings; failures
    // are still recorded by PrinterServiceImpl in print_job_history.
    private val printScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val cards = TableStatusCards(tables, employees)

    override suspend fun getOrdersByTableSessionId(tableSessionId: Long): List<OrderDto.OrderResponseDto> {
        if (tableSessionId <= 0) throw validationFailed("Table session ID must be positive")
        return tx.run { orderResponses.toResponses(repository.bySession(tableSessionId), withTseData = true) }
    }

    override suspend fun createOrder(
        request: OrderDto.CreateOrderRequestDto,
        employeeId: String,
        deviceId: String,
        actorCapabilities: Set<Capability>,
        allowVoucherProduct: Boolean,
    ): OrderDto.OrderResponseDto {
        val call = OrderCreateCall(request, employeeId, deviceId, actorCapabilities, allowVoucherProduct)
        // The audit wraps the retries (real-TSE QA rt14): a conflict a retry resolves is not a failure and must not
        // leave a FAILED row; only the final outcome is audited. Audited as CREATE_ORDER, as `createBill` is audited
        // as CREATE_BILL: a steep discount or a custom price granted under a manager step-up must leave a row naming
        // that manager (`TEMPORARY_SESSION`, R5-1).
        val prepared =
            auditor.audited(createOrderAudit(call)) {
                withRetryThrows(operationName = "createOrder(tableSession=${request.tableInfoId})", config = RetryConfig.AGGRESSIVE) {
                    val settings = prepareSettings()
                    tx.run(write = true, isolation = Isolation.REPEATABLE_READ) { createInTransaction(call, settings) }
                }
            }
        return completeCreated(prepared)
    }

    override suspend fun prepareSettings(): OrderCreateSettings {
        // The counter row is created in its own READ COMMITTED transaction, outside the order's snapshot
        // (OrderNumberAllocator); the order transaction only increments it.
        numbers.ensureSeeded()
        return OrderCreateSettings(
            tseMode = configManager.getTseMode(),
            vatMapping = vatMappingOrFallback(),
            printEnabled = configManager.isPrinterSettingsEnabled(),
            roundRobin = configManager.isRoundRobinAssignment(),
        )
    }

    /**
     * The shop's VAT mapping. A failed read falls back as the suspend `VatMappingUtil.determineVat` does: JsonNull
     * does not parse, so every line takes the fallback class.
     */
    private suspend fun vatMappingOrFallback(): JsonElement =
        try {
            configManager.getVatMapping()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("OrderServiceImpl.createOrder: failed to read the VAT mapping, the lines take the fallback class", e)
            JsonNull
        }

    override fun createInTransaction(
        call: OrderCreateCall,
        settings: OrderCreateSettings,
    ): PreparedOrder {
        val request = call.request
        logger.info("OrderServiceImpl.createOrder: creating order for tableSessionId=${request.tableInfoId}")

        // The terminal resolution and the fiscal-signing guard run FAIL-FAST, before anything is written, so a
        // rejection rolls back nothing. requireSigningTerminal rejects non-terminal (admin-web) clients from fiscal
        // ops and standardizes the not-found code to CARD_TERMINAL_NOT_FOUND (TerminalSigningGuard).
        val terminal = requireSigningTerminal(terminalRepository, call.deviceId, settings.tseMode)

        // 1. Validate request
        try {
            request.validate()
        } catch (e: IllegalArgumentException) {
            throw validationFailed(e.message ?: "Invalid order request")
        }

        // 2. The employee the order is registered under
        val employee = employees.getEmployeeById(UUID.fromString(call.employeeId)) ?: throw employeeNotFound(call.employeeId)

        // 2a. No pricing under the station account (E-2). Before the capability checks in 4b and independent of
        // them: a discount of up to 20 % needs no capability, so the station mask alone let an order station book
        // 16,90 € at 15,21 €. Keyed on who the order is registered under, not on the device: a manager's own login
        // at the station prices as the manager.
        requireMayPriceLinesAs(request, employee.role)

        val (session, ownerDecision) = resolveSession(request, employee, settings.roundRobin)

        // Reject writes to a completed session. The tableId path already resolves an active session, but the legacy
        // tableInfoId path can still target a completed one. MUST come before the auto-heal below, otherwise a
        // completed session would be resurrected as the table's current session.
        if (session.completed) {
            throw PosException(
                PosErrorCode.SESSION_ALREADY_CLOSED,
                HttpStatusCode.Conflict,
                "Cannot create order: session ${session.id} is already completed",
            )
        }

        // Defensive table status check: correct an inconsistent state.
        val table = checkNotNull(tables.findById(session.tableId)) { "session ${session.id} points at missing table ${session.tableId}" }
        if (table.tableStatus != TableStatus.OCCUPIED) {
            logger.warn("OrderServiceImpl.createOrder: table ${table.id} status is ${table.tableStatus}, correcting to OCCUPIED")
            tables.occupy(table.id, session.id)
        }

        // Write the (already locked) table row, so this order and a concurrent bill completion on the same table have
        // a genuine write-write conflict, not just overlapping row locks. Under REPEATABLE_READ a row lock gives
        // mutual exclusion but does NOT refresh the other transaction's snapshot: without this write a bill could
        // complete the session on a stale snapshot that never saw the new OPEN items below. The write makes the loser
        // take a serialization error and retry with a fresh snapshot, where it observes the committed OPEN items (the
        // bill then skips completion) or the completed session (the order opens a fresh one). Do NOT remove it; the
        // row locks alone do not close the race.
        tables.touch(table.id)

        // Training mode compatibility
        if (session.isTraining != employee.trainingMode) {
            throw PosException(
                PosErrorCode.TRAINING_MODE_MISMATCH,
                HttpStatusCode.Conflict,
                "Cannot create order: employee training mode (${employee.trainingMode}) " +
                    "does not match session training mode (${session.isTraining})",
            )
        }

        // 3. The order, numbered on this transaction
        val orderNumber = numbers.next()
        val orderId = repository.insert(orderNumber, employee.id, session.id, employee.trainingMode, terminal.id)
        logger.info("OrderServiceImpl.createOrder: created orderId=$orderId, orderNumber=$orderNumber, training=${employee.trainingMode}")

        // 4. The lines
        if (request.orderItems.isEmpty()) {
            throw orderHasNoItems()
        }
        // One query for every referenced product; the per-line lookup keeps PRODUCT_NOT_FOUND per line.
        val productsById = products.findByIds(request.orderItems.map { it.productId })
        val lines =
            request.orderItems.withIndex().flatMap { (index, itemRequest) ->
                writeLines(call, settings, orderId, session.id, employee, productsById, index, itemRequest)
            }

        // 5. The total, the sum of what the lines were written with
        val orderTotal = lines.fold(BigDecimal.ZERO) { sum, line -> sum + line.written.finalPrice }
        repository.confirm(orderId, orderTotal.toDecimal())
        logger.info("OrderServiceImpl.createOrder: completed total=$orderTotal, itemCount=${lines.size}")

        // 6. What the commit hands on, all from the values written, at the column scales (what a re-read returns)
        val views = lines.map { it.view }
        val order = checkNotNull(repository.findById(orderId)) { "order $orderId vanished after its insert" }
        val processData = ProcessDataBuilder.build(processType = ProcessType.BESTELLUNG_V1, items = views.toGroupedOrderItemResponseDto())
        val printJobs =
            if (settings.printEnabled) {
                kitchenTickets(order, employee, session, terminal.name, lines.map { it.view to productsById.getValue(it.view.productId) })
            } else {
                emptyList()
            }
        val response = order.toOrderResponseDto(employee.employeeNumber, views, tseQr = null).withRotationOutcome(ownerDecision)
        // The live table card, read after the writes (it carries the session's open amount).
        val card = cards.card(table.id, TableStatus.OCCUPIED, owner = session.employeeId, session = session.toCardRef())

        return PreparedOrder(
            response = response,
            orderId = orderId,
            orderNumber = orderNumber,
            signing =
                SaleSigningRequest(
                    kind = SaleSigningKind.ORDER,
                    processData = processData,
                    referenceId = orderId.toString(),
                    clientId = terminal.clientId,
                    entityType = TseEntityType.ORDER,
                ),
            printJobs = printJobs,
            takeAway = table.isTakeaway,
            rotated = ownerDecision?.rotated == true,
            card = card,
        )
    }

    /**
     * The session the order attaches to, locked (TABLE before SESSION), and the owner decision when the order opens
     * the table. Two paths:
     *  - Structural (preferred): the client sends `tableId`; the SERVER resolves the table's active session under
     *    the table-row lock, opening a fresh one if none is active. This makes the server the source of truth and
     *    defeats stale session ids: a stale `tableInfoId` is ignored when `tableId` is present.
     *  - Legacy: the client sends only `tableInfoId` (a session id); backward compatibility.
     *
     * LOCK ORDERING INVARIANT (project-wide): the TABLE row lock BEFORE the SESSION row lock, never a table after a
     * session in the same transaction. Bill creation and completion lock TABLE-then-SESSION too, so order creation
     * and bill completion serialise on the table row. Do NOT introduce a SESSION-then-TABLE order anywhere.
     */
    private fun resolveSession(
        request: OrderDto.CreateOrderRequestDto,
        employee: EmployeeRecord,
        roundRobin: Boolean,
    ): Pair<TableSessionRecord, OwnerDecision?> {
        val requestedTableId = request.tableId ?: return lockedLegacySession(request.tableInfoId) to null
        // Lock the table row first so concurrent opens and completions of the same table serialise (as in
        // RTableServiceImpl.getOrCreateSessionByTableId).
        if (!tables.lockRow(requestedTableId)) throw tableNotFound(requestedTableId)
        val lockedTable = checkNotNull(tables.findById(requestedTableId)) { "table $requestedTableId vanished under its lock" }
        // Who owns the session if this order OPENS one. Resolved only when the table has no active session, so
        // reusing one never touches the rotation cursor, and under the table lock before the session opens:
        // r_table -> rotation lock -> ORDER_ROTATION_CURSOR (1003). The pick runs on THIS transaction, so its cursor
        // write commits or rolls back with the order. The first order IS the table's opening, so a new session's
        // owner follows the explicit-open rule: the named waiter, else the rotation pick, else the acting employee.
        // An order station never owns the session (spec 2026-09-14 §4.1). The till's expected next employee only
        // feeds `rotationShifted`; a mismatch never refuses the open.
        val opensTable = sessions.activeByTable(requestedTableId) == null
        val ownerDecision =
            if (opensTable) {
                ownerPolicy.ownerDecisionForNewSession(
                    lockedTable,
                    OwnerRequest(
                        acting = employee,
                        forEmployeeNumber = request.forEmployeeNumber,
                        expectedNextEmployeeId = request.expectedNextEmployeeId,
                    ),
                    roundRobin,
                )
            } else {
                null
            }
        val owner = ownerDecision?.employee ?: employee
        if (opensTable && lockedTable.isVirtual && !lockedTable.isTakeaway) {
            // QUICK_SALE / VOUCHER sessions are created by their own flows; one opened here is unreachable from a
            // floor plan and wedges the Z-Bon (E2E-2026-09-18 #4). Checked after the owner so an order station keeps
            // its own, more specific 409 STATION_TABLE_VIRTUAL; a person's owner rule never rotates on a virtual
            // table, so reaching here touched no rotation cursor.
            throw PosException(
                PosErrorCode.TABLE_VIRTUAL_NOT_ORDERABLE,
                HttpStatusCode.Conflict,
                "Table ${lockedTable.tableNumber} is virtual and cannot be opened by an order",
            )
        }
        // A new session takes its training flag from its OWNER, and a rotated owner is not the acting employee.
        // Refuse before the session exists, so real items never open a training session (and a trainee's never
        // open a real one).
        if (owner.trainingMode != employee.trainingMode) {
            throw PosException(
                PosErrorCode.TRAINING_MODE_MISMATCH,
                HttpStatusCode.Conflict,
                "Cannot create order: rotated owner ${owner.employeeNumber} of table " +
                    "${lockedTable.tableNumber} has training mode (${owner.trainingMode}), " +
                    "employee training mode is (${employee.trainingMode})",
            )
        }
        // An already open session keeps its training flag; an order from the other mode is refused here as the 409
        // the clients map, instead of the lifecycle's IllegalStateException reaching StatusPages as a 500 (QA NF-2).
        sessions.activeByTable(lockedTable.id)?.let { open ->
            if (open.isTraining != owner.trainingMode) {
                throw PosException(
                    PosErrorCode.TRAINING_MODE_MISMATCH,
                    HttpStatusCode.Conflict,
                    "Cannot create order: table ${lockedTable.tableNumber} has an open " +
                        "${if (open.isTraining) "training" else "real"} session, " +
                        "employee training mode is (${owner.trainingMode})",
                )
            }
        }
        // The active session, or a fresh one opened under the table lock we hold; then its row lock
        // (table-then-session), so this order shares the session lock with bill creation and completion.
        val resolved = lifecycle.getOrCreate(lockedTable, owner).second
        sessions.lockRow(resolved.id)
        return resolved to ownerDecision
    }

    /**
     * The legacy path: only a session id. Its table id is read without a lock (a session's table is immutable),
     * then the table row is locked FIRST and the session row second, keeping TABLE before SESSION even though the
     * auto-heal may write the table row.
     */
    private fun lockedLegacySession(sessionId: Long): TableSessionRecord {
        val tableId = (sessions.findById(sessionId) ?: throw sessionNotFound(sessionId)).tableId
        if (!tables.lockRow(tableId)) throw tableNotFound(tableId)
        if (!sessions.lockRow(sessionId)) throw sessionNotFound(sessionId)
        return sessions.findById(sessionId) ?: throw sessionNotFound(sessionId)
    }

    /**
     * Checks and writes the lines of [itemRequest] (one per unit of its quantity, each with its options) on order
     * [orderId] in session [sessionId]; returns each line as written and as its view.
     */
    @Suppress("LongParameterList")
    private fun writeLines(
        call: OrderCreateCall,
        settings: OrderCreateSettings,
        orderId: Long,
        sessionId: Long,
        employee: EmployeeRecord,
        productsById: Map<Long, ProductRecord>,
        index: Int,
        itemRequest: OrderItemDto.CreateOrderItemRequestDto,
    ): List<WrittenLine> {
        // 4a. Find product
        val product =
            productsById[itemRequest.productId]
                ?: throw PosException(
                    PosErrorCode.PRODUCT_NOT_FOUND,
                    HttpStatusCode.NotFound,
                    "Product not found: ${itemRequest.productId}",
                )

        // 4a'. A voucher is sold through the voucher sale, never ordered (QA MD-10).
        if (product.productType == ProductType.VOUCHER && !call.allowVoucherProduct) {
            throw voucherProductNotOrderable(product.productNumber)
        }

        // 4b. Custom price and high discount authority, from the set the route gate resolved for this request
        // (group, station mask, plus an active step-up). Re-resolving it from the employee's GROUP alone could not
        // see a step-up: a manager's PIN lent DISCOUNT_GRANT, the till unlocked 25 %, and this check refused it (R5-1).
        if (itemRequest.customPrice &&
            !PriceAuthority.mayUseCustomPrice(call.actorCapabilities, product.allowCustomPrice)
        ) {
            throw PosException(
                PosErrorCode.CUSTOM_PRICE_NOT_ALLOWED,
                HttpStatusCode.Forbidden,
                "Employee ${employee.employeeNumber} does not have permission to set custom prices for product ${product.productNumber}",
            )
        }

        if (!PriceAuthority.mayApplyDiscount(call.actorCapabilities, itemRequest.discount)) {
            throw PosException(
                PosErrorCode.DISCOUNT_NOT_ALLOWED,
                HttpStatusCode.Forbidden,
                "Employee ${employee.employeeNumber} does not have permission to apply discounts greater than 20%",
            )
        }

        // 4c. Resolve grouped selections (preferred) or legacy flat extras. Sending both would price only the
        // selections and silently drop the extras.
        if (itemRequest.selections != null && !itemRequest.extras.isNullOrEmpty()) {
            throw PosException(
                PosErrorCode.VALIDATION_FAILED,
                HttpStatusCode.BadRequest,
                "Send an order line's options as selections or as extras, not both",
            )
        }
        val selections =
            itemRequest.selections
                ?: itemRequest.extras?.map {
                    OrderItemDto.SelectedOptionRequestDto(optionId = it, groupId = null, quantity = 1)
                }
                ?: emptyList()

        val (resolvedOptions, extrasDelta) =
            if (itemRequest.selections != null) {
                resolveSelections(product, selections)
            } else {
                // The legacy path carries no group, so it can never satisfy a required group: run the min/max check
                // with nothing chosen first (QA MD-03).
                resolveSelections(product, emptyList())
                resolveLegacyExtras(selections)
            }

        // 4d. VAT. Deposit / return lines: Anhang C ties a Warenumschließung to the MAIN product's rate, modeled via
        // the PfandType's configured VAT class (one PfandType per rate family; see determineDepositVat, BPOS-10).
        val vat =
            if (product.isDeposit || product.isDepositReturn) {
                val pfandVatClass = product.pfandTypeId?.let { pfandTypes.findById(it)?.vatClass }
                VatMappingUtil.determineDepositVat(pfandVatClass, product.productNumber, vats::findById)
            } else {
                VatMappingUtil.determineVat(product.productType, itemRequest.takeAway, false, settings.vatMapping, vats::findById)
            }

        // 4e. Pricing. Money leaves the price computation at 2dp so everything downstream (VAT split, signed
        // processData buckets, printed Beleg) agrees to the cent (round-3 TSER-5); scale-4 residue made the signed
        // buckets truncate below the payment sum.
        val discount = BigDecimal.valueOf(itemRequest.discount)
        val unitPrice = if (!itemRequest.customPrice) product.price.toBigDecimal() else toBigDecimal(itemRequest.unitPrice)
        val finalPrice = ((unitPrice + extrasDelta) * discount).setScale(2, RoundingMode.HALF_UP)

        if (itemRequest.quantity <= 0) {
            throw validationFailed("Item quantity must be positive")
        }

        // 4f. One line per unit, each with the resolved options snapshotted onto it.
        val written = Written(unitPrice, finalPrice, discount)
        val lines =
            List(itemRequest.quantity) {
                val lineId =
                    orderItemRepository.insert(
                        NewOrderItem(
                            orderId = orderId,
                            sessionId = sessionId,
                            productId = product.id,
                            unitPrice = unitPrice.toDecimal(),
                            finalPrice = finalPrice.toDecimal(),
                            vatId = vat.id,
                            discount = discount.toDecimal(),
                            customPrice = itemRequest.customPrice,
                            takeAway = itemRequest.takeAway,
                            sideNotes = itemRequest.sideNotes,
                        ),
                    )
                // The group id is a resolution handle, not a label: it lets the captured option be re-priced off its
                // (group, option) placement if the line is ever re-submitted. Null on the legacy path.
                orderItemRepository.insertExtras(
                    resolvedOptions.map { opt ->
                        NewItemExtra(lineId, opt.optionId, opt.name, opt.delta.toDecimal(), opt.groupName, opt.groupId, opt.quantity)
                    },
                )
                WrittenLine(written, lineView(lineId, orderId, product, vat, written, itemRequest, resolvedOptions))
            }

        logger.info(
            "OrderServiceImpl.createOrder: created ${itemRequest.quantity} items " +
                "for productId=${itemRequest.productId} (index=$index)",
        )
        return lines
    }

    /**
     * The view of a line this create wrote, its money at the column scales: unit and final price and the option
     * deltas at [MONEY_SCALE], the discount at [DISCOUNT_SCALE], set HALF_UP as the column adapter writes them. That
     * is what a re-read returns, and the AVBestellung signs it: two custom prices `16.9` and `16.90` are the same
     * stored `16.9000` and so one Bestellzeile (the grouping compares with `BigDecimal.equals`).
     */
    @Suppress("LongParameterList")
    private fun lineView(
        lineId: Long,
        orderId: Long,
        product: ProductRecord,
        vat: VatRecord,
        written: Written,
        itemRequest: OrderItemDto.CreateOrderItemRequestDto,
        options: List<ResolvedOption>,
    ): OrderLineView =
        OrderLineView(
            id = lineId,
            orderId = orderId,
            productId = product.id,
            productNumber = product.productNumber,
            productName = product.name,
            productEnName = product.enName,
            productChName = product.chName,
            productType = product.productType,
            unitPrice = written.unitPrice.atScale(MONEY_SCALE),
            finalPrice = written.finalPrice.atScale(MONEY_SCALE),
            itemStatus = ItemStatus.OPEN,
            vatId = vat.id,
            vatClass = vat.vatClass,
            vatRate = vat.vatRate.toBigDecimal(),
            discount = written.discount.atScale(DISCOUNT_SCALE),
            customPrice = itemRequest.customPrice,
            takeAway = itemRequest.takeAway,
            transferred = false,
            sideNotes = itemRequest.sideNotes,
            extras =
                options.map { opt ->
                    OrderLineExtraView(
                        optionId = opt.optionId,
                        name = opt.name,
                        priceDelta = opt.delta.atScale(MONEY_SCALE),
                        groupName = opt.groupName,
                        groupId = opt.groupId,
                        quantity = opt.quantity,
                    )
                },
        )

    /**
     * The kitchen and bar tickets of [order]: its [lines] grouped by the active printer locations their products'
     * categories print at, in line order; each ticket names the waiter (emu21 NOTE-x: a station order is
     * attributed to the shared terminal account, the ticket names the table's waiter instead).
     */
    private fun kitchenTickets(
        order: OrderRecord,
        employee: EmployeeRecord,
        session: TableSessionRecord,
        stationName: String?,
        lines: List<Pair<OrderLineView, ProductRecord>>,
    ): List<OrderPrintJob> {
        val locationsByCategory = printerLocationRepository.locationsByCategoryIds(lines.map { it.second.categoryId }.distinct())
        val viewsByLocation: Map<PrinterLocationRecord, List<OrderLineView>> =
            lines
                .flatMap { (view, product) -> locationsByCategory[product.categoryId].orEmpty().map { location -> location to view } }
                .groupBy(keySelector = { it.first }, valueTransform = { it.second })
        val sessionWaiter = if (session.employeeId == employee.id) employee else employees.getEmployeeById(session.employeeId)
        val waiterLabel =
            KitchenTicketWaiter.label(
                orderedBy = KitchenTicketWaiter.Staff(employee.employeeNumber, employee.role),
                sessionWaiter = sessionWaiter?.let { KitchenTicketWaiter.Staff(it.employeeNumber, it.role) },
                stationName = stationName,
            )
        return viewsByLocation.mapNotNull { (location, views) ->
            if (!location.isActive) return@mapNotNull null
            logger.info("OrderServiceImpl.createOrder: printer location '${location.printerLocation}' has ${views.size} items to print")
            OrderPrintJob(
                orderDto = order.toOrderResponseDto(employee.employeeNumber, views, tseQr = null).copy(employeeId = waiterLabel),
                printerId = location.setup.id,
                language = location.language,
            )
        }
    }

    override suspend fun completeCreated(prepared: PreparedOrder): OrderDto.OrderResponseDto {
        // The live table status (open amount), now that the order committed.
        NotificationService.notifyTableStatusUpdate(prepared.card)
        // The commit holds no table/rotation/config lock any more. A failed or rolled-back open never gets here, so it
        // publishes nothing; a retried one publishes once.
        if (prepared.rotated) RotationNextNotifier.publishCurrent()

        // The TSE signing, through the sale-signing gateway, outside every transaction. The fiscal guard ran before
        // the order was written (createInTransaction), so a post-commit check could no longer roll anything back.
        // The attempt and its outcome run to completion even when the caller is cancelled: nothing re-drives an order.
        signToCompletion { signAndRecord(prepared) }

        // Print (fire-and-forget, detached so an offline printer doesn't keep the response waiting on TCP connect/write).
        prepared.printJobs.forEach { job ->
            printScope.launch {
                try {
                    printerService.printOrder(job.orderDto, job.printerId, job.language, prepared.takeAway)
                } catch (e: Exception) {
                    logger.warn("OrderServiceImpl.createOrder: printing failed for order ${prepared.orderNumber}, printer ${job.printerId}: ${e.message}")
                }
            }
        }

        return prepared.response
    }

    /**
     * Signs the committed order [prepared] and records the outcome on it: the TSE transaction and status, and in
     * QUEUE mode its Nachsignierung entry (`PENDING` when the enqueue fails — nothing re-drives it then). In FAIL
     * mode the order is CANCELLED and the 503 `TSE_SIGNING_FAILED` returned for [signToCompletion] to throw.
     */
    private suspend fun signAndRecord(prepared: PreparedOrder): PosException? {
        val decision = saleSigning.attempt(prepared.signing)
        tx.run(write = true) { repository.recordSigning(prepared.orderId, decision.transaction?.id, decision.status) }
        if (decision.enqueue) {
            try {
                saleSigning.enqueue(prepared.signing, decision)
            } catch (e: CancellationException) {
                throw e
            } catch (eq: Exception) {
                logger.error(
                    "OrderServiceImpl.createOrder: failed to queue order ${prepared.orderNumber} — it stays PENDING with no " +
                        "queue entry and no sweeper re-drives it: ${eq.message}",
                    eq,
                )
                tx.run(write = true) { repository.recordSigning(prepared.orderId, null, TseSigningStatus.PENDING) }
            }
        }
        val failure = decision.rethrow ?: return null
        // FAIL mode: the order already committed; cancel it and reject.
        logger.error("OrderServiceImpl.createOrder: TSE signing failed for ${prepared.orderNumber}, FAIL mode — cancelling order", failure)
        tx.run(write = true) { repository.setStatus(prepared.orderId, OrderStatus.CANCELLED) }
        return PosException(
            PosErrorCode.TSE_SIGNING_FAILED,
            HttpStatusCode.ServiceUnavailable,
            "TSE signing failed for order ${prepared.orderNumber}",
        )
    }

    /** The CREATE_ORDER audit of one create, naming the order it wrote. */
    private fun createOrderAudit(call: OrderCreateCall): AuditSpec<PreparedOrder> =
        AuditSpec(
            context = "createOrder(employeeId=${call.employeeId})",
            employeeId = call.employeeId,
            operation = "CREATE_ORDER",
            entityType = "ORDER",
            deviceId = call.deviceId,
            auditEntity = { AuditEntityRef(id = it.orderId.toString(), name = it.orderNumber) },
        )

    @OptIn(ExperimentalTime::class)
    override suspend fun referencePrint(
        tableId: Long,
        orderItemIds: List<Long>,
        employeeId: String,
    ) {
        if (!configManager.isPrinterSettingsEnabled()) {
            throw PosException(
                PosErrorCode.PRINTING_DISABLED,
                HttpStatusCode.Conflict,
                "Printing is not enabled",
            )
        }
        val shopHeader = referencePrintShopHeader()
        val job =
            tx.run {
                val employee =
                    employees.getEmployeeById(UUID.fromString(employeeId))
                        ?: throw employeeNotFound(employeeId)

                val table = tables.findById(tableId) ?: throw tableNotFound(tableId)

                val tableSession =
                    table.currentSession
                        ?: throw PosException(
                            PosErrorCode.TABLE_HAS_NO_SESSION,
                            HttpStatusCode.NotFound,
                            "No active session for table $tableId",
                        )

                val items = referencePrintLines(tableSession.id, orderItemIds)
                if (items.isEmpty()) {
                    throw orderHasNoItems()
                }
                val extras = orderItemRepository.extrasOf(items.map { it.id })
                val itemDtos = items.map { it.toLineView(extras[it.id].orEmpty()) }.toGroupedOrderItemResponseDto()

                val now =
                    kotlin.time.Clock.System
                        .now()
                        .toLocalDateTime(TimeZone.currentSystemDefault())
                val dateTime = now.toString().formatLocalDateTime(Language.GERMAN)

                ReferencePrintJob(shopHeader, table.tableNumber, employee.employeeNumber, dateTime, itemDtos)
            }
        // Printed after the transaction returns: no printer I/O inside a transaction (the printer service opens its own).
        val result =
            printerService.printReferencePrint(
                shopHeader = job.shopHeader,
                tableNumber = job.tableNumber,
                employeeNumber = job.employeeNumber,
                dateTime = job.dateTime,
                items = job.items,
            )
        if (!result.success) {
            throw PosException(PosErrorCode.PRINTER_UNAVAILABLE, HttpStatusCode.BadGateway, result.message)
        }
    }

    /** The default shop's receipt header (shop 1); 404 when there is none. */
    private suspend fun referencePrintShopHeader(): ShopHeaderData {
        val shopInfo =
            shopInfoService.getShopInfoById(1L)
                ?: throw PosException(
                    PosErrorCode.INTERNAL_ERROR,
                    HttpStatusCode.NotFound,
                    "No default shop found",
                )
        return ShopHeaderData(
            shopName = shopInfo.shopName,
            shopAddress = shopInfo.shopAddress,
            shopCity = shopInfo.shopCity,
            zipCode = shopInfo.zipCode?.toString(),
            shopPhone = shopInfo.shopPhone,
            shopTaxNumber = shopInfo.shopTaxNumber,
        )
    }

    /**
     * The lines a reference print lists: those of [orderItemIds] that exist, in the order named, without the
     * cancelled ones; or, when none is named, session [sessionId]'s lines that are neither cancelled nor paid.
     */
    private fun referencePrintLines(
        sessionId: Long,
        orderItemIds: List<Long>,
    ): List<OrderItemRecord> {
        if (orderItemIds.isEmpty()) {
            return orderItemRepository
                .bySession(sessionId, null)
                .filter { it.itemStatus != ItemStatus.CANCELLED && it.itemStatus != ItemStatus.PAID }
        }
        val byId = orderItemRepository.findByIds(orderItemIds).associateBy { it.id }
        return orderItemIds.mapNotNull(byId::get).filter { it.itemStatus != ItemStatus.CANCELLED }
    }

    /**
     * Resolves grouped selections to (snapshotRows, totalDelta) using the authoritative
     * per-placement delta from choice_group_option, and validates min/max per attached group.
     */
    private fun resolveSelections(
        product: ProductRecord,
        selections: List<OrderItemDto.SelectedOptionRequestDto>,
    ): Pair<List<ResolvedOption>, BigDecimal> {
        val attachedGroupIds = productChoiceGroupRepository.getGroupIdsForProduct(product.id)
        val resolved = mutableListOf<ResolvedOption>()
        var total = BigDecimal.ZERO
        val perGroupCount = mutableMapOf<Int, Int>()

        // Batch-load groups, option placements and extras up front, as records (one query each). The
        // lookups below throw the same errors at the same points as before.
        val selectionGroupIds = selections.mapNotNull { it.groupId }.distinct()
        val optionsByGroupId = choiceGroupRepository.optionsOf(selectionGroupIds)
        val groupsById = choiceGroupRepository.findByIds((selectionGroupIds + attachedGroupIds).distinct())
        val extrasById = productExtrasRepository.findByIds(selections.map { it.optionId }.distinct())

        selections.forEach { sel ->
            val gid =
                sel.groupId
                    ?: throw PosException(
                        PosErrorCode.CHOICE_SELECTION_INVALID,
                        HttpStatusCode.BadRequest,
                        "Option ${sel.optionId} has no group",
                    )
            if (gid !in attachedGroupIds) {
                throw PosException(
                    PosErrorCode.CHOICE_SELECTION_INVALID,
                    HttpStatusCode.BadRequest,
                    "Group $gid is not attached to product ${product.id}",
                )
            }
            // Locate the placement row (group_id, option_id) for the authoritative delta.
            val placement =
                optionsByGroupId[gid].orEmpty().firstOrNull { it.optionId == sel.optionId }
                    ?: throw PosException(
                        PosErrorCode.CHOICE_SELECTION_INVALID,
                        HttpStatusCode.BadRequest,
                        "Option ${sel.optionId} is not in group $gid",
                    )
            val delta = placement.priceDelta.toBigDecimal()
            val group =
                groupsById[gid]
                    ?: throw PosException(
                        PosErrorCode.CHOICE_SELECTION_INVALID,
                        HttpStatusCode.BadRequest,
                        "Group $gid not found",
                    )
            // A deleted (inactive) extra is no longer offered by its groups; a stale till must not
            // still sell it (admin21 NOTE-c21).
            val extra =
                extrasById[sel.optionId]?.takeIf { it.isActive }
                    ?: throw PosException(
                        PosErrorCode.CHOICE_SELECTION_INVALID,
                        HttpStatusCode.BadRequest,
                        "Option ${sel.optionId} is no longer offered",
                    )
            val name = extra.name
            resolved += ResolvedOption(sel.optionId, name, delta, group.name, gid, sel.quantity)
            total += delta.multiply(BigDecimal(sel.quantity))
            perGroupCount[gid] = (perGroupCount[gid] ?: 0) + sel.quantity
        }

        // Validate min/max for every attached group.
        attachedGroupIds.forEach { gid ->
            val group = groupsById[gid] ?: return@forEach
            if (!group.isActive) return@forEach
            val chosen = perGroupCount[gid] ?: 0
            if (chosen < group.minSelections || chosen > group.maxSelections) {
                throw PosException(
                    PosErrorCode.CHOICE_SELECTION_INVALID,
                    HttpStatusCode.BadRequest,
                    "Group '${group.name}' requires ${group.minSelections}..${group.maxSelections} selections, got $chosen",
                )
            }
        }
        return resolved to total
    }

    private fun voucherProductNotOrderable(productNumber: String) =
        PosException(
            PosErrorCode.VOUCHER_PRODUCT_NOT_ORDERABLE,
            HttpStatusCode.BadRequest,
            "Product $productNumber is a voucher; sell it through the voucher sale (POST /api/vouchers), not as an order line",
        )

    /** Legacy path: each extra contributes its own `price` as the delta; group name is null. */
    private fun resolveLegacyExtras(selections: List<OrderItemDto.SelectedOptionRequestDto>): Pair<List<ResolvedOption>, BigDecimal> {
        val resolved = mutableListOf<ResolvedOption>()
        var total = BigDecimal.ZERO
        // Batch-load extras in one query; the per-selection lookup preserves the original
        // EXTRA_NOT_FOUND error.
        val extrasById = productExtrasRepository.findByIds(selections.map { it.optionId }.distinct())
        selections.forEach { sel ->
            val extra =
                extrasById[sel.optionId]
                    ?: throw PosException(
                        PosErrorCode.EXTRA_NOT_FOUND,
                        HttpStatusCode.NotFound,
                        "ProductExtras not found: ${sel.optionId}",
                    )
            val price = extra.price.toBigDecimal()
            resolved += ResolvedOption(sel.optionId, extra.name, price, null, null, sel.quantity)
            total += price.multiply(BigDecimal(sel.quantity))
        }
        return resolved to total
    }

    /** What a reference print sends, read in [referencePrint]'s transaction and printed after it commits. */
    private data class ReferencePrintJob(
        val shopHeader: ShopHeaderData,
        val tableNumber: String,
        val employeeNumber: String,
        val dateTime: String,
        val items: List<OrderItemDto.OrderItemResponseDto>,
    )

    private data class ResolvedOption(
        val optionId: Int,
        val name: String,
        val delta: BigDecimal,
        val groupName: String?,
        /** Null on the legacy flat-extras path, which has no group. */
        val groupId: Int?,
        val quantity: Int,
    )

    /**
     * Refuses an order in which any line is discounted or custom-priced when the order is registered
     * under an employee who may not price lines (`PriceAuthority.mayPriceLinesAs` — the order
     * station's shared account) — the server half of the order station's missing discount/price
     * controls (finding E-2, rule 8).
     *
     * Reuses `DISCOUNT_NOT_ALLOWED` / `CUSTOM_PRICE_NOT_ALLOWED`: the caller is not allowed that
     * discount or price, which is exactly what those codes already tell the client.
     */
    private fun requireMayPriceLinesAs(
        request: OrderDto.CreateOrderRequestDto,
        attributedRole: EmployeeRole,
    ) {
        if (PriceAuthority.mayPriceLinesAs(attributedRole)) return
        if (request.orderItems.any { it.customPrice }) {
            throw PosException(
                PosErrorCode.CUSTOM_PRICE_NOT_ALLOWED,
                HttpStatusCode.Forbidden,
                "A custom price cannot be set under the station account",
            )
        }
        if (request.orderItems.any { PriceAuthority.isDiscounted(it.discount) }) {
            throw PosException(
                PosErrorCode.DISCOUNT_NOT_ALLOWED,
                HttpStatusCode.Forbidden,
                "A discount cannot be applied under the station account",
            )
        }
    }

    /**
     * Tells the till the table went to someone other than the employee it showed as next. Only a shifted
     * decision sets the fields; otherwise the response keeps its defaults.
     */
    private fun OrderDto.OrderResponseDto.withRotationOutcome(decision: OwnerDecision?): OrderDto.OrderResponseDto {
        if (decision == null || !decision.rotationShifted) return this
        val owner = decision.employee
        return copy(
            rotationShifted = true,
            rotationOwner =
                RotationDto.EmployeeRefDto(
                    employeeId = owner.id.toString(),
                    employeeNumber = owner.employeeNumber,
                    displayName = owner.infoFirstName,
                ),
        )
    }

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )

    private fun employeeNotFound(employeeId: String) =
        PosException(
            PosErrorCode.EMPLOYEE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Employee not found: $employeeId",
        )

    private fun tableNotFound(tableId: Long) =
        PosException(
            PosErrorCode.TABLE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Table not found: $tableId",
        )

    private fun sessionNotFound(sessionId: Long) =
        PosException(
            PosErrorCode.TABLE_HAS_NO_SESSION,
            HttpStatusCode.NotFound,
            "TableSession not found: $sessionId",
        )

    private fun orderHasNoItems() =
        PosException(
            PosErrorCode.ORDER_HAS_NO_ITEMS,
            HttpStatusCode.BadRequest,
            "Order has no items",
        )

    /** The money one request line was written with, at the scales it was computed at. */
    private data class Written(
        val unitPrice: BigDecimal,
        val finalPrice: BigDecimal,
        val discount: BigDecimal,
    )

    /** One line this create wrote: its money as written and its view at the column scales. */
    private data class WrittenLine(
        val written: Written,
        val view: OrderLineView,
    )

    private fun BigDecimal.atScale(scale: Int): BigDecimal = toDecimal().setScale(scale).toBigDecimal()

    private companion object {
        /** Scale of `t_order_item.unit_price`/`final_price` and `item_extras.price_delta_snapshot`. */
        const val MONEY_SCALE = 4

        /** Scale of `t_order_item.discount` (`numeric(4,2)`). */
        const val DISCOUNT_SCALE = 2
    }
}
