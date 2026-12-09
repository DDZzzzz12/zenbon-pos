package org.example.project.features.order.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.order.ItemTransferHistoryDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.ProcessType
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.domain.enums.voucher.VoucherInvalidationSource
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.bill.domain.service.SaleSigningKind
import org.example.project.features.bill.domain.service.SaleSigningRequest
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.domain.models.ItemTransferRecord
import org.example.project.features.order.domain.models.NewCancellation
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.order.domain.repository.CancellationRepository
import org.example.project.features.order.domain.repository.ItemTransferRepository
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.features.order.mapper.OrderLineView
import org.example.project.features.order.mapper.negativeItemQuantity
import org.example.project.features.order.mapper.toGroupedOrderItemResponseDto
import org.example.project.features.order.mapper.toLineView
import org.example.project.features.order.mapper.toOrderItemResponseDto
import org.example.project.features.table.data.service.TableSessionLifecycle
import org.example.project.features.table.domain.models.TableSessionRecord
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.table.domain.service.TableSessionOwnerPolicy
import org.example.project.features.table.mapper.SessionCardRef
import org.example.project.features.table.mapper.TableStatusCards
import org.example.project.features.table.mapper.toCardRef
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.terminal.domain.requireSigningTerminal
import org.example.project.features.voucher.domain.service.VoucherLedger
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.builder.ProcessDataBuilder
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.errorHandling.RetryConfig
import org.example.project.utils.errorHandling.withRetryThrows
import org.example.project.utils.formatter.formatDecimal
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.log.AuditEntityRef
import org.example.project.utils.toBigDecimal
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.util.UUID

/**
 * Concrete implementation of [OrderItemService].
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Migrated from Result<T, Error> in Stage B Batch 2.
 */
class OrderItemServiceImpl(
    private val cancellationRepository: CancellationRepository,
    private val transferRepository: ItemTransferRepository,
    private val saleSigning: SaleSigningGateway,
    private val terminalRepository: TerminalRepository,
    private val configManager: IShopConfigurationManager,
    private val ownerPolicy: TableSessionOwnerPolicy,
    private val voucherLedger: VoucherLedger,
    private val tx: Transactor,
    private val orderItems: OrderItemRepository,
    private val sessions: TableSessionRepository,
    private val employees: EmployeeRepository,
    private val tables: RTableRepository,
    private val lifecycle: TableSessionLifecycle,
    private val auditor: OperationAuditor,
) : OrderItemService {
    private val logger = LoggerFactory.getLogger(OrderItemServiceImpl::class.java)

    private val cards = TableStatusCards(tables, employees)

    override suspend fun getItemForTableSession(
        sessionId: Long,
        itemStatus: String?,
    ): List<OrderItemDto.OrderItemResponseDto> {
        val status =
            itemStatus?.let {
                try {
                    ItemStatus.valueOf(it.uppercase())
                } catch (e: IllegalArgumentException) {
                    throw PosException(
                        PosErrorCode.VALIDATION_FAILED,
                        HttpStatusCode.BadRequest,
                        "Invalid itemStatus value: $itemStatus",
                    )
                }
            }
        return tx.run { lineViews(orderItems.bySession(sessionId, status)).toGroupedOrderItemResponseDto() }
    }

    override suspend fun getCancellations(
        startDate: String,
        endDate: String,
    ): List<OrderItemDto.CancellationResponseDto> {
        val startDateTime = parseDateTime(startDate, "startDate")
        val endDateTime = parseDateTime(endDate, "endDate")
        return tx.run {
            val cancellations = cancellationRepository.createdBetween(startDateTime, endDateTime)
            val records = orderItems.findByIds(cancellations.map { it.orderItemId })
            val lines = lineViews(records).associateBy { it.id }
            val items = records.associateBy { it.id }
            val tableNumbers = tableNumbersOf(items.values.map { it.sessionId })
            val numbers = employeeNumbers(cancellations.map { it.employeeId })
            cancellations.map { cancellation ->
                val item = items.getValue(cancellation.orderItemId)
                OrderItemDto.CancellationResponseDto(
                    cancellationId = cancellation.id,
                    orderItemId = lines.getValue(item.id).toOrderItemResponseDto(),
                    canceledAmount = item.finalPrice.toBigDecimal().toDecimalString(),
                    reason = cancellation.reason,
                    employeeNumber = numbers.getValue(cancellation.employeeId),
                    createdAt = cancellation.createdAt.toString(),
                    sessionId = item.sessionId,
                    tableNumber = tableNumbers.getValue(item.sessionId),
                )
            }
        }
    }

    override suspend fun getTransferHistory(tableSessionId: Long): List<ItemTransferHistoryDto.ItemTransferHistoryResponseDto> =
        tx.run {
            transferResponses(transferRepository.bySession(tableSessionId)) { transfer ->
                if (transfer.toSessionId == tableSessionId) "IN" else "OUT"
            }
        }

    override suspend fun getTransfers(
        startDate: String,
        endDate: String,
    ): List<ItemTransferHistoryDto.ItemTransferHistoryResponseDto> {
        val startDateTime = parseDateTime(startDate, "startDate")
        val endDateTime = parseDateTime(endDate, "endDate")
        return tx.run {
            val transfers = transferRepository.between(startDateTime, endDateTime)
            val sessionsById = sessionsOf(transfers.flatMap { listOf(it.fromSessionId, it.toSessionId) })
            // Exclude transfers where either session is training
            val real =
                transfers.filter { transfer ->
                    !sessionsById.getValue(transfer.fromSessionId).isTraining && !sessionsById.getValue(transfer.toSessionId).isTraining
                }
            transferResponses(real) { transfer -> if (transfer.fromSessionId == transfer.toSessionId) "IN" else "OUT" }
        }
    }

    /**
     * [transfers] as history entries, in their order, with [direction] per transfer: the moved lines (one
     * `findByIds` and one `extrasOf` for all), their total in `BigDecimal`, the sessions' table numbers and the
     * employee numbers. Runs inside the caller's transaction.
     */
    private fun transferResponses(
        transfers: List<ItemTransferRecord>,
        direction: (ItemTransferRecord) -> String,
    ): List<ItemTransferHistoryDto.ItemTransferHistoryResponseDto> {
        if (transfers.isEmpty()) return emptyList()
        val lines = lineViewsById(transfers.flatMap { it.itemIds })
        val tableNumbers = tableNumbersOf(transfers.flatMap { listOf(it.fromSessionId, it.toSessionId) })
        val numbers = employeeNumbers(transfers.map { it.employeeId })
        return transfers.map { transfer ->
            val items =
                transfer.itemIds
                    .distinct()
                    .sorted()
                    .mapNotNull(lines::get)
            ItemTransferHistoryDto.ItemTransferHistoryResponseDto(
                transferId = transfer.id,
                direction = direction(transfer),
                fromTableNumber = tableNumbers.getValue(transfer.fromSessionId),
                toTableNumber = tableNumbers.getValue(transfer.toSessionId),
                employeeName = numbers.getValue(transfer.employeeId),
                transferTime = transfer.transferTime.toString(),
                items = items.toGroupedOrderItemResponseDto(),
                totalAmount = formatDecimal(items.fold(BigDecimal.ZERO) { sum, line -> sum + line.finalPrice }),
            )
        }
    }

    /** [records] as line views with their options (one `extrasOf`), in their order. */
    private fun lineViews(records: List<OrderItemRecord>): List<OrderLineView> {
        val extras = orderItems.extrasOf(records.map { it.id })
        return records.map { it.toLineView(extras[it.id].orEmpty()) }
    }

    /** The lines among [ids] that exist, as line views keyed by id (one `findByIds`, one `extrasOf`). */
    private fun lineViewsById(ids: Collection<Long>): Map<Long, OrderLineView> = lineViews(orderItems.findByIds(ids)).associateBy { it.id }

    /** The sessions among [ids], keyed by id; each must exist (a foreign key holds it). */
    private fun sessionsOf(ids: Collection<Long>): Map<Long, TableSessionRecord> =
        ids.distinct().associateWith { id -> checkNotNull(sessions.findById(id)) { "table session $id is missing" } }

    /** The table number of each session among [ids]. */
    private fun tableNumbersOf(ids: Collection<Long>): Map<Long, String> = sessionsOf(ids).mapValues { it.value.tableNumber }

    /** The employee number of each of [ids]; each must exist (a foreign key holds it). */
    private fun employeeNumbers(ids: Collection<UUID>): Map<UUID, String> {
        val distinct = ids.distinct()
        val numbers = employees.employeeNumbersByIds(distinct)
        distinct.forEach { id -> checkNotNull(numbers[id]) { "employee $id is missing" } }
        return numbers
    }

    private fun parseDateTime(
        value: String,
        name: String,
    ): LocalDateTime =
        try {
            LocalDateTime.parse(value)
        } catch (e: IllegalArgumentException) {
            throw validationFailed("Invalid $name: $value")
        }

    /**
     * `CANCEL_ORDER_ITEMS` has always been in [OperationAuditor]'s critical list and `OrderItemRoutes` documents
     * that the cancellation "is recorded on the TSE and in the audit trail" (E2E-2026-09-20 #4). The audit row is
     * written by the wrapper, which also stamps `authorization_type` from any elevation in force, or
     * `APPROVAL_REQUEST` with the approving manager when this runs as a deferred action — `DeferredActionExecutor`
     * puts an `ApprovalAuthorization` on the coroutine context, because the route has already answered 202 and no
     * `AuthorizationResult` reaches this layer (E2E-2026-09-20 round 2, R2-1). It wraps the retries, so a conflict a
     * retry resolves leaves no FAILED row, and the signing, so a FAIL-mode revert is audited as the failure it is.
     *
     * Three steps: [cancelInTransaction] writes everything in one REPEATABLE_READ write transaction, retried on a
     * serialization failure; then, after the commit and outside every transaction, the table card is sent and the
     * batch is signed once ([completeCancelled]). Nothing external runs inside a transaction or a retry, so a
     * rolled-back attempt announces nothing and the batch is never signed twice.
     */
    override suspend fun cancelOrderItems(
        item: List<Long>,
        employeeId: String,
        deviceId: String,
        reason: String?,
        sourceTableId: Long,
    ): OrderItemDto.OrderItemOperationResultDto =
        auditor.audited(
            AuditSpec(
                context = "cancelOrderItems(items=${item.size}, sourceTableId=$sourceTableId)",
                employeeId = employeeId,
                operation = "CANCEL_ORDER_ITEMS",
                entityType = "OrderItem",
                deviceId = deviceId,
                auditEntity = { AuditEntityRef(id = sourceTableId.toString(), name = it.message) },
            ),
        ) {
            val prepared =
                withRetryThrows(operationName = "cancelOrderItems(table=$sourceTableId, items=${item.size})", config = RetryConfig.AGGRESSIVE) {
                    val mode = configManager.getTseMode()
                    tx.run(write = true, isolation = Isolation.REPEATABLE_READ) {
                        cancelInTransaction(item, employeeId, deviceId, reason, sourceTableId, mode)
                    }
                }
            completeCancelled(prepared)
        }

    /**
     * The writes of [cancelOrderItems], on the caller's write transaction, in today's order of checks and
     * exceptions. Reads and writes go through records and shared SQL only, so nothing
     * here reads a row through a cache that missed one of these writes.
     */
    @Suppress("LongParameterList")
    private fun cancelInTransaction(
        item: List<Long>,
        employeeId: String,
        deviceId: String,
        reason: String?,
        sourceTableId: Long,
        mode: TseMode,
    ): PreparedCancellation {
        // The terminal resolution and the fiscal-signing guard run FAIL-FAST, before any cancellation row exists, so
        // a rejection rolls back nothing. requireSigningTerminal rejects non-terminal (admin-web) clients from fiscal
        // ops and standardizes the not-found code to CARD_TERMINAL_NOT_FOUND (TerminalSigningGuard).
        val terminal = requireSigningTerminal(terminalRepository, deviceId, mode)

        // 1. The employee, the table and its active session
        val employee = employees.getEmployeeById(UUID.fromString(employeeId)) ?: throw employeeNotFound(employeeId)
        val table = tables.findById(sourceTableId) ?: throw tableNotFound(sourceTableId)
        val current = table.currentSession ?: throw validationFailed("No active session for table: $sourceTableId")
        val session = checkNotNull(sessions.findById(current.id)) { "table $sourceTableId points at missing session ${current.id}" }
        if (session.completed) {
            throw PosException(
                PosErrorCode.SESSION_ALREADY_CLOSED,
                HttpStatusCode.Conflict,
                "Cannot cancel items: session ${session.id} is already completed",
            )
        }

        // 1b. Training mode
        if (session.isTraining != employee.trainingMode) {
            throw PosException(
                PosErrorCode.TRAINING_MODE_MISMATCH,
                HttpStatusCode.Conflict,
                "Cannot cancel items: employee training mode (${employee.trainingMode}) " +
                    "does not match session training mode (${session.isTraining})",
            )
        }

        // 2. The lines: each named one must be an OPEN line of this session. Read here, at the column scales.
        val lines = lineViews(orderItems.bySession(session.id, ItemStatus.OPEN).filter { it.id in item })
        if (lines.isEmpty() || lines.size != item.size) {
            throw validationFailed("Invalid item IDs: expected ${item.size}, found ${lines.size}")
        }
        val lineIds = lines.map { it.id }

        // 3. ONE payload for the whole cancel action (M2), from the lines as read.
        //
        // Anhang I p.113/117: the reversal sign lives in MENGE only; the Preis stays the Brutto-Einzelpreis.
        // Negating both signed a semantically positive order, and string-prefixing an already-negative deposit
        // price produced the malformed "--0.25" (round-3 TSER-7).
        //
        // One payload, one signature, one Vorgang — mirroring createOrder, which signs once over all of an order's
        // lines. The batch id below is what lets the export emit these N rows as that single Vorgang instead of N
        // separate Belege.
        val processData =
            ProcessDataBuilder.build(
                processType = ProcessType.BESTELLUNG_V1,
                items = lines.toGroupedOrderItemResponseDto().negativeItemQuantity(),
            )
        val batchId = UUID.randomUUID().toString()

        // 4. The cancellation rows, all carrying the batch id (M2), and the lines CANCELLED
        cancellationRepository.insertBatch(lines.map { NewCancellation(it.id, reason, employee.id, employee.trainingMode, batchId) })
        // Only lines still OPEN change; a count short of the batch means one was closed after the read above (by a bill
        // or another cancel on an engine whose isolation let it through), so the whole cancel rolls back with the
        // pre-check's refusal.
        val cancelled = orderItems.cancelOpen(lineIds)
        if (cancelled != lineIds.size) {
            throw validationFailed("Invalid item IDs: expected ${item.size}, found $cancelled")
        }

        // 4b. Invalidate the unused vouchers sold on cancelled items (one conditional UPDATE each)
        invalidateSoldVouchers(lines.filter { it.productNumber == "VOU" }.map { it.id }, reason)

        val cancelledTotal = lines.fold(BigDecimal.ZERO) { sum, line -> sum + line.finalPrice }.toDecimalString()

        // 5. Complete the session if no line remains open (the one closing rule), and the card of the table after it
        val completed = lifecycle.completeIfNoOpenItems(session.id)
        val card =
            if (completed != null) {
                // The session's OWNER, not the acting employee: sending the canceller relabelled the table on every
                // device that took the push, until someone forced an authoritative fetch (E2E-2026-09-20 #5).
                // isTraining false, as the entity card always sent it for a closed session.
                cards.card(
                    completed.tableId,
                    tableStatusOf(completed.tableId),
                    owner = completed.employeeId,
                    session = SessionCardRef(id = completed.id, startTime = completed.startTime, isTraining = false),
                )
            } else {
                // Lines remain open: the table stays OCCUPIED; the card carries the live open amount and names the
                // session's waiter, who may not be the employee cancelling.
                cards.card(table.id, TableStatus.OCCUPIED, owner = session.employeeId, session = session.toCardRef())
            }

        return PreparedCancellation(
            result = OrderItemDto.OrderItemOperationResultDto.forCancellation(itemIds = lineIds, totalAmount = cancelledTotal),
            signing =
                SaleSigningRequest(
                    kind = SaleSigningKind.ORDER,
                    processData = processData,
                    referenceId = batchId,
                    clientId = terminal.clientId,
                    entityType = TseEntityType.CANCELLATION,
                ),
            batchId = batchId,
            itemIds = lineIds,
            card = card,
        )
    }

    /** Invalidates the vouchers sold on the cancelled lines [voucherItemIds] that are still unused. */
    private fun invalidateSoldVouchers(
        voucherItemIds: List<Long>,
        reason: String?,
    ) {
        val vouchersByItemId = voucherLedger.vouchersForItems(voucherItemIds)
        voucherItemIds.forEach { itemId ->
            val voucher = vouchersByItemId[itemId] ?: return@forEach
            val reasonText = "Order cancelled${reason?.let { ": $it" } ?: ""}"
            if (voucherLedger.invalidateIfUnused(voucher.id, reasonText, VoucherInvalidationSource.ORDER_CANCELLED)) {
                logger.info(
                    "OrderItemServiceImpl.cancelOrderItems: invalidated voucher " +
                        "${voucher.voucherNumber} for cancelled order item $itemId",
                )
            }
        }
    }

    /** Table [tableId]'s status as this transaction sees it now. Needs the caller's transaction. */
    private fun tableStatusOf(tableId: Long): TableStatus = checkNotNull(tables.findById(tableId)) { "table $tableId vanished" }.tableStatus

    /**
     * The work after a cancel committed: the table card, then the ONE signing of the batch through the sale-signing
     * gateway, outside every transaction. The fiscal guard ran before anything was written ([cancelInTransaction]),
     * so a post-commit check could no longer roll anything back. The attempt and every write after it run to
     * completion under `NonCancellable` ([signToCompletion]) and address the batch by its id: nothing re-drives a
     * cancellation batch, so a caller cancelled even during the TSE call still gets every row signed and linked, or
     * queued, and a FAIL-mode outcome reverts the whole batch (one Vorgang, unsigned).
     */
    private suspend fun completeCancelled(prepared: PreparedCancellation): OrderItemDto.OrderItemOperationResultDto {
        // The live table status, now that the cancellation committed. SSE is a hint, corrected by the next event or
        // an authoritative fetch.
        NotificationService.notifyTableStatusUpdate(prepared.card)

        signToCompletion { signAndRecord(prepared) }
        return prepared.result
    }

    /**
     * Signs the committed batch [prepared] and records the outcome on every row: the TSE transaction and status, and
     * in QUEUE mode its one Nachsignierung entry (`PENDING` when the enqueue fails). In FAIL mode the batch is
     * reverted and the 503 `TSE_SIGNING_FAILED` returned for [signToCompletion] to throw.
     */
    private suspend fun signAndRecord(prepared: PreparedCancellation): PosException? {
        val decision = saleSigning.attempt(prepared.signing)
        tx.run(write = true) {
            cancellationRepository.recordSigning(prepared.batchId, decision.transaction?.id, decision.status)
        }
        if (decision.enqueue) {
            // referenceId is the batch id: one queue entry re-drives the whole Vorgang. An unguarded failure here
            // (it was a 22001 on a joined item list once) escaped as a 500 AFTER the cancellation had committed,
            // stranding it unsigned with no queue row at all.
            try {
                saleSigning.enqueue(prepared.signing, decision)
            } catch (e: CancellationException) {
                throw e
            } catch (eq: Exception) {
                logger.error(
                    "OrderItemServiceImpl.cancelOrderItems: failed to queue cancellation batch " +
                        "${prepared.batchId} — it stays PENDING with no queue entry and no sweeper re-drives it",
                    eq,
                )
                tx.run(write = true) { cancellationRepository.setSigningStatus(prepared.batchId, TseSigningStatus.PENDING) }
            }
        }
        val failure = decision.rethrow ?: return null
        // FAIL mode: the whole batch is one Vorgang and it went unsigned, so revert all of it.
        logger.error("OrderItemServiceImpl.cancelOrderItems: TSE signing failed, FAIL mode — reverting cancellation", failure)
        tx.run(write = true) {
            orderItems.setStatus(prepared.itemIds, ItemStatus.OPEN)
            cancellationRepository.deleteBatch(prepared.batchId)
        }
        return PosException(
            PosErrorCode.TSE_SIGNING_FAILED,
            HttpStatusCode.ServiceUnavailable,
            "TSE signing failed for cancellation of items ${prepared.itemIds}",
        )
    }

    /**
     * Audited for the same reason as [cancelOrderItems] — see its KDoc. The audit wraps the retries, so a conflict a
     * retry resolves leaves no FAILED row.
     *
     * [transferInTransaction] writes everything in one REPEATABLE_READ write transaction, retried on a
     * serialization failure; the table cards it built are sent, and a rotation it advanced is published, only after
     * the commit. A retried attempt can pick a different rotated owner, and a rolled-back one announces nothing.
     */
    override suspend fun transferOrderItems(
        item: List<Long>,
        employeeId: String,
        deviceId: String,
        targetTableId: Long,
        currentTableId: Long,
        reason: String?,
        ownerBasisEmployeeId: String,
    ): OrderItemDto.OrderItemOperationResultDto =
        auditor.audited(
            AuditSpec(
                context = "transferOrderItems(from=$currentTableId, to=$targetTableId, items=${item.size})",
                employeeId = employeeId,
                operation = "TRANSFER_ORDER_ITEMS",
                entityType = "OrderItem",
                deviceId = deviceId,
                auditEntity = { AuditEntityRef(id = targetTableId.toString(), name = "${it.message} | Grund: $reason") },
            ),
        ) {
            val request = ItemTransferRequest(item, employeeId, targetTableId, currentTableId, reason, ownerBasisEmployeeId)
            val (transferResult, tableCards, rotated) =
                withRetryThrows(
                    operationName = "transferOrderItems(from=$currentTableId, to=$targetTableId, items=${item.size})",
                    config = RetryConfig.AGGRESSIVE,
                ) {
                    // Read before the transaction: the owner policy is non-suspend and runs inside it.
                    val roundRobin = configManager.isRoundRobinAssignment()
                    tx.run(write = true, isolation = Isolation.REPEATABLE_READ) { transferInTransaction(request, roundRobin) }
                }
            tableCards.forEach { NotificationService.notifyTableStatusUpdate(it) }
            // A station's transfer onto a free table advanced the rotation cursor. The transaction has committed
            // and no table/rotation/config lock is held any more, which publishCurrent requires. A rolled-back
            // attempt never gets here; a retried one publishes once.
            if (rotated) RotationNextNotifier.publishCurrent()
            transferResult
        }

    /**
     * The body of [transferOrderItems], on its REPEATABLE_READ write transaction, in today's order of checks:
     * employee (404) → both tables locked ascending → source active session (400) → training (409) → target (404)
     * → every locked table written → items (400) → owner basis (404) → owner decision → owner training (409) →
     * target session → transfer row → item moves → source close → cards. Reads and writes go through records and
     * shared SQL only, so nothing here reads a row through a cache that missed one of
     * these writes.
     *
     * Lock order: the `r_table` rows of the source AND target, ascending by id (`RTableRepository.lockRow`) → the
     * rotation lock → `ORDER_ROTATION_CURSOR` (1003) → `CONFIG_ROW_INSERT` (1004) (inside the owner policy's
     * rotation pick) → session rows. Tables come first, in one global order, so opposite transfers cannot deadlock
     * each other, and neither can a concurrent `createOrder`, which holds its table lock while it waits for the
     * rotation lock. Postgres cannot detect a cycle that runs through that in-process lock.
     *
     * Under REPEATABLE_READ the row locks give mutual exclusion but do NOT by themselves refresh a concurrent
     * transaction's snapshot: a transfer into an already-open target writes no table or session row of its own, so
     * a bill that snapshotted the target table earlier would otherwise wait on the lock and then complete the
     * session without ever seeing the moved-in OPEN items. Writing every locked table row ([RTableRepository.touch])
     * right after the target lookup forces that bill to retry against a fresh snapshot instead.
     */
    private fun transferInTransaction(
        request: ItemTransferRequest,
        roundRobin: Boolean,
    ): Triple<OrderItemDto.OrderItemOperationResultDto, List<NotificationDto.TableStatusUpdateDto>, Boolean> {
        val employeeId = request.employeeId
        val currentTableId = request.currentTableId
        val targetTableId = request.targetTableId

        // 1. The employee, then both table rows locked ascending (an unknown id locks nothing and is refused below)
        val employee = employees.getEmployeeById(UUID.fromString(employeeId)) ?: throw employeeNotFound(employeeId)
        val lockedTables =
            listOf(currentTableId, targetTableId)
                .distinct()
                .sorted()
                .filter { tables.lockRow(it) }

        val currentSession =
            sessions.activeByTable(currentTableId)
                ?: throw validationFailed("No active session for table: $currentTableId")

        // 1b. Validate training mode
        if (currentSession.isTraining != employee.trainingMode) {
            throw PosException(
                PosErrorCode.TRAINING_MODE_MISMATCH,
                HttpStatusCode.Conflict,
                "Cannot transfer items: employee training mode (${employee.trainingMode}) " +
                    "does not match source session training mode (${currentSession.isTraining})",
            )
        }

        val targetTable = (if (targetTableId in lockedTables) tables.findById(targetTableId) else null) ?: throw tableNotFound(targetTableId)

        // 1c-lock. Write every locked table row so a bill that took its REPEATABLE_READ snapshot before this transfer
        // started has a genuine write-write conflict, not just an overlapping row lock: without this write a bill
        // could complete the target session on a stale snapshot that never saw the moved-in OPEN items — the same
        // corruption OrderServiceImpl guards against at its 2b-lock. The loser takes a serialization error and
        // retries with a fresh snapshot. Do NOT remove this; the row locks alone do not close the race.
        lockedTables.forEach { tables.touch(it) }

        // 2. Validate items (any status, as the session's lines always were read) — before the owner/session
        // resolution below, so an invalid item list never advances the rotation cursor on an attempt that is about
        // to roll back.
        val lines = lineViews(orderItems.bySession(currentSession.id, status = null).filter { it.id in request.item })
        if (lines.isEmpty() || lines.size != request.item.size) {
            throw validationFailed("Invalid item IDs: expected ${request.item.size}, found ${lines.size}")
        }
        val lineIds = lines.map { it.id }

        // If the transfer OPENS the target table, an order station never owns that session; a person still does
        // (spec 2026-09-14 §4.1, §8). Resolved only when no session is active. The owner follows whoever ASKED (the
        // station, or the cashier at a till), not a manager lent to that device to authorise it: [employee] is the
        // actor on the records, never the table's owner.
        val ownerBasis =
            if (request.ownerBasisEmployeeId == employeeId) {
                employee
            } else {
                employees.getEmployeeById(UUID.fromString(request.ownerBasisEmployeeId))
                    ?: throw employeeNotFound(request.ownerBasisEmployeeId)
            }
        val ownerDecision =
            if (sessions.activeByTable(targetTableId) == null) {
                ownerPolicy.ownerDecisionForBookingOpen(targetTable, ownerBasis, roundRobin)
            } else {
                null
            }
        val targetOwner = ownerDecision?.employee ?: employee
        val rotated = ownerDecision?.rotated == true
        // A new session takes its training flag from its OWNER, and a rotated owner is not the acting employee.
        // Refuse before the session exists, so real items never move into a training session (and a trainee's
        // never into a real one).
        if (targetOwner.trainingMode != employee.trainingMode) {
            throw PosException(
                PosErrorCode.TRAINING_MODE_MISMATCH,
                HttpStatusCode.Conflict,
                "Cannot transfer items: rotated owner ${targetOwner.employeeNumber} of table " +
                    "${targetTable.tableNumber} has training mode (${targetOwner.trainingMode}), " +
                    "employee training mode is (${employee.trainingMode})",
            )
        }
        val (_, targetSession) = lifecycle.getOrCreate(targetTable, targetOwner)

        // 3. Record one transfer event covering all items, then move them. Validation above guarantees every item
        // belongs to currentSession, so a single from-session is correct.
        transferRepository.insert(lineIds, currentSession.id, targetSession.id, employee.id, request.reason)
        orderItems.moveToSession(lineIds, targetSession.id, transferred = true)

        val transferredTotal = lines.fold(BigDecimal.ZERO) { sum, line -> sum + line.finalPrice }.toDecimalString()
        val operationResult =
            OrderItemDto.OrderItemOperationResultDto.forTransfer(
                itemIds = lineIds,
                targetTableId = targetTableId,
                totalAmount = transferredTotal,
            )

        // 4. Complete the current session when nothing OPEN is left on it (the one closing rule).
        val completedSession = lifecycle.completeIfNoOpenItems(currentSession.id)

        // BOTH cards go out on BOTH exits. When the source session survives with fewer items its openAmount changed:
        // without its card every floor plan keeps the pre-transfer total until someone taps refresh (E2E-2026-09-15
        // N6). The target's amount changed as well — whether this transfer opened it or it was already occupied — so
        // its card is never conditional on a new session having been created: guarding it on "getOrCreate CREATED a
        // session" left an already-occupied target showing its pre-transfer total whenever the source emptied out
        // (E2E-2026-09-16 F14). Both are built here, after the writes, and sent only after commit.
        val sourceCard =
            if (completedSession == null) {
                openedTableCard(currentSession.id)
            } else {
                // 5. The source session was completed as all its open items were transferred: the card names the
                // acting employee and the closed session.
                cards.card(
                    completedSession.tableId,
                    tableStatusOf(completedSession.tableId),
                    owner = employee.id,
                    session = SessionCardRef(id = completedSession.id, startTime = completedSession.startTime, isTraining = false),
                )
            }
        return Triple(operationResult, listOf(sourceCard, openedTableCard(targetSession.id)), rotated)
    }

    /**
     * Card for a table whose session [sessionId] is open — the transfer's target, whether this transfer opened that
     * session or joined one that already existed, or the source while it survives the move. It names the session's
     * owner, who may not be the acting employee, and `isTraining` false, as the entity card always sent it.
     * Needs the caller's transaction.
     */
    private fun openedTableCard(sessionId: Long): NotificationDto.TableStatusUpdateDto {
        val session = checkNotNull(sessions.findById(sessionId)) { "session $sessionId vanished before its card" }
        return cards.card(
            session.tableId,
            tableStatusOf(session.tableId),
            owner = session.employeeId,
            session = SessionCardRef(id = session.id, startTime = session.startTime, isTraining = false),
        )
    }

    // --- PosException helpers ---

    private fun employeeNotFound(id: String) =
        PosException(
            PosErrorCode.EMPLOYEE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Employee not found: $id",
        )

    private fun tableNotFound(id: Long) =
        PosException(
            PosErrorCode.TABLE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Table not found: $id",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
