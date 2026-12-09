/**
 * Implementation of RTableService.
 *
 * Throws [PosException] on errors. Migrated from Result<T, Error> in Stage B
 * Batch 10 commit 4/4. Retires the OrderItemServiceImpl boundary adapter
 * (catch PosException -> toLegacyError) added in 3b6559dc.
 */
package org.example.project.features.table.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.setup.InitialSetupDto
import org.example.project.core.domain.dto.table.RTableDto
import org.example.project.core.domain.dto.table.TableSessionDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.employee.isTerminal
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationService
import org.example.project.core.websocket.PendingBillingRequestStore
import org.example.project.db.Transactor
import org.example.project.features.bill.domain.requireMayBillAs
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.data.service.RotationNextNotifier
import org.example.project.features.order.domain.repository.ItemTransferRepository
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.features.product.data.service.CatalogImportLog
import org.example.project.features.table.domain.models.LocationTypeRecord
import org.example.project.features.table.domain.models.RTableFilter
import org.example.project.features.table.domain.models.RTableRecord
import org.example.project.features.table.domain.models.RTableSessionRef
import org.example.project.features.table.domain.models.RTableValues
import org.example.project.features.table.domain.models.TablePositionChange
import org.example.project.features.table.domain.repository.CombinableTablesRepository
import org.example.project.features.table.domain.repository.LocationTypeRepository
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.table.domain.service.OwnerRequest
import org.example.project.features.table.domain.service.RTableService
import org.example.project.features.table.domain.service.TableSessionOwnerPolicy
import org.example.project.features.table.mapper.RTableResponses
import org.example.project.features.table.mapper.SessionCardRef
import org.example.project.features.table.mapper.TableSessionResponses
import org.example.project.features.table.mapper.TableStatusCards
import org.example.project.features.table.mapper.toCardRef
import org.example.project.features.table.mapper.toResponse
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.SystemRecordGuard
import org.example.project.utils.builder.CsvReader
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.AuditEntityRef
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.slf4j.LoggerFactory
import java.util.UUID

class RTableServiceImpl(
    private val tableRepository: RTableRepository,
    private val sessions: TableSessionRepository,
    private val sessionResponses: TableSessionResponses,
    private val transferRepository: ItemTransferRepository,
    private val orderItems: OrderItemRepository,
    private val orderItemService: OrderItemService,
    private val combinableTablesRepository: CombinableTablesRepository,
    private val ownerPolicy: TableSessionOwnerPolicy,
    private val lifecycle: TableSessionLifecycle,
    private val configManager: IShopConfigurationManager,
    private val employees: EmployeeRepository,
    private val tx: Transactor,
    private val locationTypes: LocationTypeRepository,
    private val auditor: OperationAuditor,
) : RTableService {
    private val logger = LoggerFactory.getLogger(RTableServiceImpl::class.java)
    private val responses = RTableResponses(tableRepository, employees)
    private val cards = TableStatusCards(tableRepository, employees)

    /**
     * Opens table [tableId] (or returns its open session) in one write transaction, under the table row lock. The
     * rotation pick runs between the lock and the session insert in that transaction, so a failed open rolls the
     * rotation cursor back with it. Lock order: `r_table` -> rotation lock -> 1003 -> 1004, as the order open takes
     * them (`TableSessionLifecycle`). The round-robin setting is read before the transaction; the table card and the
     * rotation's new "next" are published only after commit.
     */
    override suspend fun getOrCreateSessionByTableId(
        tableId: Long,
        employeeId: String,
        forEmployeeNumber: String?,
    ): TableSessionDto.TableSessionResponseDto {
        val roundRobin = configManager.isRoundRobinAssignment()
        val (response, card, rotated) =
            tx.run(write = true) { openTable(tableId, employeeId, forEmployeeNumber, roundRobin) }

        card?.let { NotificationService.notifyTableStatusUpdate(it) }
        // After commit, holding no table/rotation/config lock: a rolled-back open never reaches here.
        if (rotated) RotationNextNotifier.publishCurrent()
        return response
    }

    /**
     * The body of [getOrCreateSessionByTableId] on its write transaction: the session response, the card to send
     * after commit (null when the table was already open) and whether the rotation pick ran.
     */
    private fun openTable(
        tableId: Long,
        employeeId: String,
        forEmployeeNumber: String?,
        roundRobin: Boolean,
    ): Triple<TableSessionDto.TableSessionResponseDto, NotificationDto.TableStatusUpdateDto?, Boolean> {
        // Lock the table row first so concurrent opens of the same table serialize: the loser blocks here, then
        // reads the row as OCCUPIED and returns early below.
        if (!tableRepository.lockRow(tableId)) throw tableNotFound(tableId)
        val table = tableRepository.findById(tableId) ?: throw tableNotFound(tableId)
        val current = table.currentSession

        if (current != null && table.tableStatus == TableStatus.OCCUPIED) {
            val open = checkNotNull(sessions.findById(current.id)) { "table $tableId points at missing session ${current.id}" }
            return Triple(sessionResponses.toResponse(open), null, false)
        }
        if (table.tableStatus != TableStatus.FREE || current != null) throw employeeNotFound(employeeId)

        val acting = employees.getEmployeeById(UUID.fromString(employeeId)) ?: throw employeeNotFound(employeeId)
        // Under the table lock and before the session insert, so the rotation pick keeps the r_table -> rotation
        // lock -> 1003 order. An order station never owns the session (spec 2026-09-14): for a station the policy
        // returns the rotation pick or throws a 409; for a person it returns the named, rotated or acting employee.
        // No expectation on this legacy path, so it never reports a shift; it only publishes.
        val decision = ownerPolicy.ownerDecisionForNewSession(table, OwnerRequest(acting, forEmployeeNumber), roundRobin)
        if (table.isVirtual && !table.isTakeaway) {
            // QUICK_SALE / VOUCHER sessions are created by their own flows; one opened here is unreachable from a
            // floor plan and wedges the Z-Bon (E2E-2026-09-18 #4). Checked after the owner, as in OrderServiceImpl,
            // so an order station keeps its 409 STATION_TABLE_VIRTUAL; a person's owner rule never rotates on a
            // virtual table.
            throw PosException(
                PosErrorCode.TABLE_VIRTUAL_NOT_ORDERABLE,
                HttpStatusCode.Conflict,
                "Table ${table.tableNumber} is virtual and cannot be opened",
            )
        }

        val (created, session) = lifecycle.getOrCreate(table, decision.employee)
        // An already open session keeps its owner and leaves the table as it was; only a new one occupies it.
        val status = if (created) TableStatus.OCCUPIED else table.tableStatus
        val card = cards.card(table.id, status, owner = session.employeeId, session = session.toCardRef())
        return Triple(sessionResponses.toResponse(session), card, decision.rotated)
    }

    override suspend fun getCurrentSessionOrNull(tableId: Long): TableSessionDto.TableSessionResponseDto? =
        tx.run {
            val table = tableRepository.findById(tableId) ?: throw tableNotFound(tableId)
            table.currentSession
                ?.takeIf { !it.completed }
                ?.let { ref -> sessionResponses.toResponse(checkNotNull(sessions.findById(ref.id)) { "table $tableId points at missing session ${ref.id}" }) }
        }

    override suspend fun getAllTables(
        limit: Int?,
        offset: Int?,
        status: TableStatus?,
        locationTypeId: Long?,
        includeInactive: Boolean,
    ): RTableDto.RTableListResponseDto =
        tx.run {
            val records = tableRepository.list(RTableFilter(status, locationTypeId, includeInactive), limit, offset)

            val tables = responses.toResponses(records)
            logger.debug(
                "getAllTables: returned {} tables (status={}, locationTypeId={})",
                tables.size,
                status,
                locationTypeId,
            )
            RTableDto.RTableListResponseDto(
                tables = tables,
                totalCount = tables.size,
                returnedCount = tables.size,
                appliedFilters =
                    RTableDto.FilterInfo(
                        status = status?.name,
                        type = locationTypeId?.toString(),
                        limit = limit,
                        offset = offset,
                    ),
            )
        }

    override suspend fun getTableById(id: Long): RTableDto.RTableResponseDto =
        tx.run {
            val table = tableRepository.findById(id) ?: throw tableNotFound(id)
            responses.toResponse(table)
        }

    override suspend fun createTable(
        employeeId: String,
        request: RTableDto.CreateRTableRequestDto,
    ): RTableDto.RTableResponseDto {
        val response =
            auditor.mutate(
                spec = AuditSpec(context = "createTable(employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.RTABLE,
                        logOperation = LogOperation.CREATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.id.toString(), dto.tableNumber, "Created table '${dto.tableNumber}'")
                        },
                    ),
            ) {
                val table = createRecord(request)
                logger.info("createTable: created new table={}", request.tableNumber)
                responses.toResponse(table)
            }
        NotificationService.notifyDataChange(
            ChangeEntityType.RTABLE,
            DataChangeOperation.CREATED,
            response.id,
            excludeEmployeeId = employeeId,
        )
        return response
    }

    override suspend fun updateTable(
        employeeId: String,
        id: Long,
        request: RTableDto.UpdateRTableRequestDto,
    ): RTableDto.RTableResponseDto {
        if (!request.hasChanges()) {
            logger.debug("updateTable: no changes provided for table id={}", id)
            return getTableById(id)
        }

        val response =
            auditor.mutate(
                spec = AuditSpec(context = "updateTable(id=$id, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.RTABLE,
                        logOperation = LogOperation.UPDATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.id.toString(), dto.tableNumber, "Updated table '${dto.tableNumber}'")
                        },
                    ),
            ) {
                requireNotSystemTable(id, "changed")
                val table = updateRecord(id, request) ?: throw tableNotFound(id)
                logger.info("updateTable: updated table id={}", id)
                responses.toResponse(table)
            }
        NotificationService.notifyDataChange(
            ChangeEntityType.RTABLE,
            DataChangeOperation.UPDATED,
            id,
            excludeEmployeeId = employeeId,
        )
        return response
    }

    override suspend fun batchUpdateTablePositions(request: RTableDto.BatchTablePositionUpdateDto): Int {
        try {
            request.validate()
        } catch (e: IllegalArgumentException) {
            throw validationFailed(e.message ?: "Invalid batch update data")
        }

        val changes =
            request.updates.map { update ->
                TablePositionChange(update.tableId, update.positionX, update.positionY, update.rotation, update.width, update.height)
            }
        val count = tx.run(write = true) { tableRepository.updatePositions(changes) }
        logger.info(
            "batchUpdateTablePositions: updated positions for {} of {} requested tables",
            count,
            request.updates.size,
        )
        NotificationService.notifyDataChange(ChangeEntityType.RTABLE, DataChangeOperation.UPDATED)
        return count
    }

    override suspend fun deleteTable(
        employeeId: String,
        id: Long,
    ): String {
        val name =
            auditor.mutate(
                spec = AuditSpec(context = "deleteTable(id=$id, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.RTABLE,
                        logOperation = LogOperation.DELETE,
                        extractLogData = { name ->
                            EntryLogData(id.toString(), name, "Deleted table '$name'")
                        },
                    ),
            ) {
                requireNotSystemTable(id, "deleted")
                combinableTablesRepository.removeAllForTable(id)
                val table = tableRepository.findById(id) ?: throw tableNotFound(id)
                if (table.currentSession?.completed == false) {
                    throw PosException(
                        PosErrorCode.TABLE_HAS_ACTIVE_SESSION,
                        HttpStatusCode.Conflict,
                        "Table has active session and cannot be deleted",
                    )
                }
                tableRepository.deactivate(id)
                logger.info("deleteTable: deactivated table id={} ({})", id, table.tableNumber)
                table.tableNumber
            }
        NotificationService.notifyDataChange(
            ChangeEntityType.RTABLE,
            DataChangeOperation.DELETED,
            id,
            excludeEmployeeId = employeeId,
        )
        return name
    }

    override suspend fun getTablesUpdatedAfter(lastSyncTime: String): List<RTableDto.RTableResponseDto> {
        val parsedDateTime =
            try {
                LocalDateTime.parse(lastSyncTime)
            } catch (e: Exception) {
                throw validationFailed("Invalid lastSyncTime: ${e.message ?: lastSyncTime}")
            }
        return tx.run {
            responses.toResponses(tableRepository.updatedAfter(parsedDateTime))
        }
    }

    /**
     * Moves or merges table [sourceTableId]'s session onto [RTableDto.TransferTableRequestDto.targetTableId], or
     * reassigns it in place when both are the same table. One write transaction takes both tables' row locks
     * first, ascending by id (TABLE before SESSION, tables ascending), and only then reads them: a racing transfer
     * or open of either table waits, and then sees the committed state. A second transfer of a source that was
     * already moved away therefore answers 409 `TABLE_HAS_NO_SESSION`. The writes run on records through shared SQL
     * and [TableSessionLifecycle]; the table cards are built inside the transaction, after the writes, and sent
     * only after commit.
     */
    override suspend fun transferTable(
        sourceTableId: Long,
        request: RTableDto.TransferTableRequestDto,
        managerId: String,
        deviceId: String?,
    ): RTableDto.TransferTableResponseDto =
        auditor.audited(
            AuditSpec(
                context = "transferTable(source=$sourceTableId, target=${request.targetTableId}, manager=$managerId)",
                employeeId = managerId,
                operation = "TRANSFER_TABLE",
                entityType = "TABLE_SESSION",
                // Without the device the audit cannot see a manager sign-in lent to it: the row said DIRECT.
                deviceId = deviceId,
                // The session that moved or was reassigned. `forItemTransfer` leaves `sessionId` null:
                // those items went into the TARGET's session, whose id the DTO never carries, and the
                // ids it does carry are TABLE ids, which under entityType=TABLE_SESSION would collide
                // numerically with an unrelated real session. So that branch declines by returning null
                // — see AuditEntityRef — while the other two carry the source session's own id.
                auditEntity = { response ->
                    response.sessionId?.let { sessionId ->
                        AuditEntityRef(id = sessionId.toString(), name = "${response.message} | Grund: ${request.reason}")
                    }
                },
                auditState = { Json.encodeToString(it) },
            ),
        ) {
            try {
                request.validate()
            } catch (e: IllegalArgumentException) {
                throw validationFailed(e.message ?: "Invalid transfer request")
            }

            val (response, pendingNotifications) =
                tx.run(write = true) { transferInTransaction(sourceTableId, request, managerId) }

            pendingNotifications.forEach { NotificationService.notifyTableStatusUpdate(it) }
            response
        }

    /**
     * The body of [transferTable] on its write transaction: the response and the table cards to send after
     * commit. The checks keep their order: both table locks, the same-table-same-owner refusal, the source
     * session (409), the target employee (404), a terminal target (400), the manager (404).
     */
    private fun transferInTransaction(
        sourceTableId: Long,
        request: RTableDto.TransferTableRequestDto,
        managerId: String,
    ): TransferOutcome {
        val locked = lockTablesInIdOrder(listOf(sourceTableId, request.targetTableId))
        val sourceTable = locked.getValue(sourceTableId)
        val targetTable = locked.getValue(request.targetTableId)

        if (sourceTableId == request.targetTableId) {
            val sourceEmployeeNumber = sourceTable.currentSession?.let { employeeNumberOf(it.employeeId) }
            if (sourceEmployeeNumber == request.targetEmployeeNumber) {
                throw validationFailed("Cannot transfer to the same table with the same employee")
            }
        }

        val sourceSession =
            sourceTable.currentSession
                ?: throw PosException(
                    PosErrorCode.TABLE_HAS_NO_SESSION,
                    HttpStatusCode.Conflict,
                    "Source table $sourceTableId has no active session to transfer",
                )

        val targetSession = targetTable.currentSession

        val targetEmployee =
            employees.getEmployeeByEmployeeNumber(request.targetEmployeeNumber)
                ?: throw employeeNotFound(request.targetEmployeeNumber)

        // Spec 2026-09-14: a terminal account (an order station's shared employee) never owns a table session.
        if (targetEmployee.role.isTerminal()) throw terminalCannotOwnSession(targetEmployee)

        val manager = employees.getEmployeeById(UUID.fromString(managerId)) ?: throw employeeNotFound(managerId)

        return when {
            // Scenario 0: same table, different employee - reassign only
            sourceTableId == request.targetTableId -> reassignSession(sourceTable, sourceSession, targetEmployee)

            // Scenario 1: target has active session - transfer items to it
            targetSession != null && targetTable.tableStatus == TableStatus.OCCUPIED ->
                transferItemsToExistingSession(
                    sourceTable = sourceTable,
                    sourceSession = sourceSession,
                    targetTable = targetTable,
                    targetSession = targetSession,
                    employee = manager,
                    reason = request.reason,
                )

            // Scenario 2: target has no session - move entire session
            else -> moveSessionToTable(sourceTable, sourceSession, targetTable, targetEmployee, request.reason)
        }
    }

    /**
     * Takes the row lock of every table in [tableIds] ascending by id, the one table lock order, and returns the
     * tables by id, each read after its lock. The first unknown id (in id order) throws 404 `TABLE_NOT_FOUND`.
     * Needs the caller's write transaction.
     */
    private fun lockTablesInIdOrder(tableIds: List<Long>): Map<Long, RTableRecord> =
        tableIds.distinct().sorted().associateWith { id ->
            if (!tableRepository.lockRow(id)) throw tableNotFound(id)
            tableRepository.findById(id) ?: throw tableNotFound(id)
        }

    /** Scenario 0 of [transferTable]: session [session] of [table] gets [owner]; no table row changes. */
    private fun reassignSession(
        table: RTableRecord,
        session: RTableSessionRef,
        owner: EmployeeRecord,
    ): TransferOutcome {
        check(sessions.moveToTable(session.id, table.id, owner.id)) { "Session not found: ${session.id}" }
        logger.info(
            "transferTable: reassigned session {} on table {} to employee {}",
            session.id,
            table.id,
            owner.employeeNumber,
        )
        val card = cards.card(table.id, statusOf(table.id), owner = owner.id, session = cardRefOf(session.id))
        return RTableDto.TransferTableResponseDto.forSessionMove(
            sourceTableId = table.id,
            targetTableId = table.id,
            sessionId = session.id,
        ) to listOf(card)
    }

    /**
     * Scenario 1 of [transferTable]: moves every OPEN line of [sourceSession] into [targetSession] as one recorded
     * transfer by [employee], closes the source session when nothing OPEN is left on it and notes both sessions.
     */
    @Suppress("LongParameterList") // both sides of the transfer, the acting manager and the reason
    private fun transferItemsToExistingSession(
        sourceTable: RTableRecord,
        sourceSession: RTableSessionRef,
        targetTable: RTableRecord,
        targetSession: RTableSessionRef,
        employee: EmployeeRecord,
        reason: String?,
    ): TransferOutcome {
        val itemIds = orderItems.bySession(sourceSession.id, ItemStatus.OPEN).map { it.id }

        if (itemIds.isEmpty()) {
            throw validationFailed("No open items to transfer from source table")
        }

        // Record one transfer event covering all items, then move them. All items were read by sourceSession, so
        // a single from-session is correct.
        transferRepository.insert(itemIds, sourceSession.id, targetSession.id, employee.id, reason)
        orderItems.moveToSession(itemIds, targetSession.id, transferred = true)

        // The one closing rule (paid/cancelled lines do not keep a session open). The old check
        // counted every line of any status, so a table with a paid round stayed OCCUPIED with
        // nothing on it after its open round moved away.
        lifecycle.completeIfNoOpenItems(sourceSession.id)?.let {
            sessions.setNote(
                sourceSession.id,
                (
                    "Table ${sourceTable.tableNumber} was transferred to another active table " +
                        "${targetTable.tableNumber}. ${reason ?: "No reason provided."}"
                ).take(SESSION_NOTE_MAX),
            )
        }

        // The note column is VARCHAR(500) and the reason may already use all 500 characters, so the
        // sentence around it is capped; the full reason is kept on the item transfer and in the audit row.
        sessions.setNote(
            targetSession.id,
            (
                "Transferred from table ${sourceTable.id} to table " +
                    "${targetTable.id}. ${reason ?: "No reason provided."}"
            ).take(SESSION_NOTE_MAX),
        )

        val sourceCard = cards.card(sourceTable.id, statusOf(sourceTable.id), owner = employee.id, session = cardRefOf(sourceSession.id))

        // The target absorbed every moved item, so its openAmount changed too and it must be
        // broadcast as well — otherwise every other device keeps the pre-transfer total on the
        // target card until someone taps refresh (E2E-2026-09-15 N6; this is the whole-table twin
        // of the per-item fix in OrderItemServiceImpl.transferInTransaction).
        //
        // Unconditional on purpose. `transferTable` routes source == target to the reassign-only
        // branch before this function is ever reached, so the two tables are always distinct and
        // this cannot emit a duplicate card. Do NOT reintroduce a "only when the target was freshly
        // opened" guard — that guard IS the bug.
        //
        // Both cards are built here, inside the caller's transaction and after its writes, so each shows the
        // state this transaction commits; they are emitted only after it commits.
        //
        // The card names the TARGET session's own owner, not the acting manager: a transfer moves
        // items, it does not change who serves the target table.
        val targetCard =
            cards.card(targetTable.id, statusOf(targetTable.id), owner = targetSession.employeeId, session = cardRefOf(targetSession.id))

        logger.info(
            "transferItemsToExistingSession: transferred {} items from table {} to table {}",
            itemIds.size,
            sourceTable.id,
            targetTable.id,
        )

        return RTableDto.TransferTableResponseDto.forItemTransfer(
            sourceTableId = sourceTable.id,
            targetTableId = targetTable.id,
            itemCount = itemIds.size,
        ) to listOf(sourceCard, targetCard)
    }

    /**
     * Scenario 2 of [transferTable]: moves [sourceSession] from [sourceTable] to [targetTable], owned by
     * [employee] ([TableSessionLifecycle.moveSession]).
     */
    private fun moveSessionToTable(
        sourceTable: RTableRecord,
        sourceSession: RTableSessionRef,
        targetTable: RTableRecord,
        employee: EmployeeRecord,
        reason: String?,
    ): TransferOutcome {
        lifecycle.moveSession(sourceSession.id, from = sourceTable.id, to = targetTable.id, employeeId = employee.id)

        logger.info(
            "moveSessionToTable: moved session {} from table {} to table {}. reason='{}'",
            sourceSession.id,
            sourceTable.id,
            targetTable.id,
            reason,
        )

        val sourceCard = cards.card(sourceTable.id, statusOf(sourceTable.id), owner = employee.id, session = null)
        val targetCard = cards.card(targetTable.id, statusOf(targetTable.id), owner = employee.id, session = cardRefOf(sourceSession.id))

        return RTableDto.TransferTableResponseDto.forSessionMove(
            sourceTableId = sourceTable.id,
            targetTableId = targetTable.id,
            sessionId = sourceSession.id,
        ) to listOf(sourceCard, targetCard)
    }

    /** Table [tableId]'s status as this transaction sees it now. Needs the caller's transaction. */
    private fun statusOf(tableId: Long): TableStatus = checkNotNull(tableRepository.findById(tableId)) { "table $tableId vanished" }.tableStatus

    /** The employee number of [employeeId]. Needs the caller's transaction. */
    private fun employeeNumberOf(employeeId: UUID): String? = employees.employeeNumbersByIds(listOf(employeeId))[employeeId]

    /**
     * The card reference of session [sessionId] as the transfer and delete cards name it: id and start time, and
     * `isTraining` false, as their entity cards (the deleted entity builder's default) always sent it.
     */
    private fun cardRefOf(sessionId: Long): SessionCardRef {
        val session = checkNotNull(sessions.findById(sessionId)) { "session $sessionId vanished before its card" }
        return SessionCardRef(id = session.id, startTime = session.startTime, isTraining = false)
    }

    /**
     * Cancels table [tableId]'s open items ([OrderItemService.cancelOrderItems], which signs the cancellations on
     * the TSE in its own transactions) and then closes the session under the table row lock. The close follows a
     * signed external effect, so it runs under [NonCancellable]: a caller cancelled after the items were cancelled
     * still gets a completed session, a FREE table and the success audit row, and the [CancellationException] is
     * rethrown to it once the delete is done. Items added between the cancel and the close answer 409
     * `TABLE_HAS_ACTIVE_SESSION` and leave the session open. A table another till reopened in between keeps its new
     * session.
     */
    override suspend fun deleteTableSession(
        tableId: Long,
        employeeId: String,
        deviceId: String,
        reason: String?,
    ) {
        auditor.audited(
            AuditSpec(
                context = "deleteTableSession(tableId=$tableId, employeeId=$employeeId, reason=$reason)",
                employeeId = employeeId,
                operation = "DELETE_TABLE_SESSION",
                entityType = "TABLE_SESSION",
                deviceId = deviceId,
            ),
        ) {
            val (sessionId, openItemIds) =
                tx.run {
                    val table = tableRepository.findById(tableId) ?: throw tableNotFound(tableId)
                    val session =
                        table.currentSession ?: throw PosException(
                            PosErrorCode.TABLE_HAS_NO_SESSION,
                            HttpStatusCode.Conflict,
                            "Table $tableId has no active session to delete",
                        )
                    session.id to sessions.openItemIds(session.id)
                }

            if (openItemIds.isNotEmpty()) {
                orderItemService.cancelOrderItems(
                    item = openItemIds,
                    employeeId = employeeId,
                    deviceId = deviceId,
                    reason = reason,
                    sourceTableId = tableId,
                )
            }

            val pendingNotification = closeDeletedSession(tableId, sessionId, employeeId)

            pendingNotification?.let { NotificationService.notifyTableStatusUpdate(it) }

            // Session ended — the owner no longer needs a recoverable billing request for this table.
            PendingBillingRequestStore.clearForTable(tableId)
        }
        // The delete has committed and is audited; a caller cancelled meanwhile now learns it was cancelled.
        currentCoroutineContext().ensureActive()
    }

    /**
     * The close of [deleteTableSession] for session [sessionId], under [NonCancellable], in one write transaction:
     * locks the table first (TABLE before SESSION), as every other session writer does, then ends the session by
     * the one closing rule ([TableSessionLifecycle.completeIfNoOpenItems]). When the table no longer points at
     * [sessionId] it ends that session alone ([TableSessionLifecycle.completeDetached]) and returns null; otherwise
     * it returns the table card to broadcast after commit.
     */
    private suspend fun closeDeletedSession(
        tableId: Long,
        sessionId: Long,
        employeeId: String,
    ): NotificationDto.TableStatusUpdateDto? =
        withContext(NonCancellable) {
            tx.run(write = true) {
                if (!tableRepository.lockRow(tableId)) throw tableNotFound(tableId)
                val table = tableRepository.findById(tableId) ?: throw tableNotFound(tableId)
                val session = table.currentSession
                if (session == null || session.id != sessionId) {
                    // cancelOrderItems already ended our session when it cancelled the last OPEN item, and the table
                    // is FREE or another till has opened a new session on it since. That session is not ours to close.
                    lifecycle.completeDetached(sessionId)
                    return@run null
                }
                if (!session.completed && lifecycle.completeIfNoOpenItems(session.id) == null) {
                    // Items were added between the cancel and this lock. Never report success for a
                    // session that is still open (E2E-2026-09-18 #3).
                    throw PosException(
                        PosErrorCode.TABLE_HAS_ACTIVE_SESSION,
                        HttpStatusCode.Conflict,
                        "Table $tableId still has open items — session not deleted",
                    )
                }
                val employee = employees.getEmployeeById(UUID.fromString(employeeId)) ?: throw employeeNotFound(employeeId)
                cards.card(tableId, statusOf(tableId), owner = employee.id, session = cardRefOf(session.id))
            }
        }

    /**
     * Each CSV row runs in its own write transaction, through the same create/update helpers as the endpoints;
     * a duplicate table number skips the row. The one `bulk-import` entry-log row is appended by
     * [OperationAuditor.mutate] once the rows are done. No id is inserted explicitly, so no sequence needs a reset.
     */
    override suspend fun importTablesCsv(
        csvContent: ByteArray,
        overwrite: Boolean,
        employeeId: String,
    ): InitialSetupDto.CsvImportResultDto {
        logger.info("importTablesCsv: starting CSV import for tables")

        val csvData = CsvReader.parseCsvBytes(csvContent, delimiter = ';', hasHeader = true)
        if (csvData.isEmpty()) throw validationFailed("CSV file is empty or could not be parsed")

        var successCount = 0
        var errorCount = 0
        val errors = mutableListOf<String>()
        // Resolved once for the whole import; `name` is not unique, so the first row in `getAll` order wins.
        val locationTypesByName =
            tx.run { locationTypes.getAll() }.groupBy { it.name }.mapValues { (_, sameName) -> sameName.first() }

        csvData.forEachIndexed { index, rowMap ->
            val rowNumber = index + 2
            importTableRow(rowMap, overwrite, locationTypesByName)?.let { error ->
                errors.add("Row $rowNumber: $error")
                errorCount++
            } ?: run { successCount++ }
        }

        val skippedCount = csvData.size - successCount - errorCount
        val result =
            InitialSetupDto.CsvImportResultDto(
                totalRows = csvData.size,
                successCount = successCount,
                errorCount = errorCount,
                skippedCount = skippedCount,
                errors = errors,
                dataType = "TABLE",
                success = errorCount == 0,
                message = buildImportMessage(successCount, errorCount, skippedCount),
            )
        return auditor.mutate(
            spec = AuditSpec(context = "importTablesCsv(overwrite=$overwrite)", employeeId = employeeId),
            entryLog = CatalogImportLog.config(ChangeEntityType.RTABLE, "tables", "tables"),
        ) { result }
    }

    /**
     * Imports a single table row from CSV map data in its own write transaction. A cancellation is rethrown;
     * every other failure is the row's error.
     *
     * @return Error message if import fails, null if successful or skipped as a duplicate
     */
    private suspend fun importTableRow(
        rowMap: Map<String, String>,
        overwrite: Boolean,
        locationTypesByName: Map<String, LocationTypeRecord>,
    ): String? =
        try {
            tx.run(write = true) { writeImportedRow(rowMap, overwrite, locationTypesByName) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message
        }

    /**
     * Runs inside the row's transaction. A missing column or unknown location type is the row's error; a
     * duplicate table number is a skip (null); any other validation failure is the row's error.
     */
    private fun writeImportedRow(
        rowMap: Map<String, String>,
        overwrite: Boolean,
        locationTypesByName: Map<String, LocationTypeRecord>,
    ): String? {
        val id = rowMap["table_id"]?.toLongOrNull()
        val tableNumber = rowMap["table_number"] ?: return "Missing 'table_number' column"
        val seats = rowMap["seats"]?.toIntOrNull()
        val locationTypeName = rowMap["location_type"] ?: return "Missing 'location_type' column"
        val positionX = rowMap["position_x"]?.toFloatOrNull()
        val positionY = rowMap["position_y"]?.toFloatOrNull()
        val rotation = rowMap["rotation"]?.toFloatOrNull()
        val width = rowMap["width"]?.toFloatOrNull()
        val height = rowMap["height"]?.toFloatOrNull()
        val locationType =
            locationTypesByName[locationTypeName.uppercase()]
                ?: return "Unknown location_type: $locationTypeName"
        return try {
            if (overwrite) {
                updateRecord(
                    id = id ?: throw IllegalArgumentException("Missing 'id' column"),
                    request =
                        RTableDto.UpdateRTableRequestDto(
                            tableNumber = tableNumber,
                            seats = seats,
                            locationTypeId = locationType.id,
                            positionX = positionX,
                            positionY = positionY,
                            rotation = rotation,
                            width = width,
                            height = height,
                        ),
                )
            } else {
                createRecord(
                    RTableDto.CreateRTableRequestDto(
                        tableNumber = tableNumber,
                        seats = if (seats == 0) null else seats,
                        locationTypeId = locationType.id,
                        positionX = positionX,
                        positionY = positionY,
                        rotation = rotation,
                        width = width,
                        height = height,
                    ),
                )
            }
            null
        } catch (e: IllegalArgumentException) {
            if (e.message?.contains("Duplicate table number") == true) {
                logger.info("importTableRow: table '{}' already exists, skipping", tableNumber)
                null
            } else {
                e.message
            }
        }
    }

    /**
     * Validates [request] and inserts the table as FREE. Runs inside the caller's transaction.
     *
     * @throws IllegalArgumentException on an invalid request or a duplicate table number
     * @throws NoSuchElementException when the location type is unknown
     */
    private fun createRecord(request: RTableDto.CreateRTableRequestDto): RTableRecord {
        request.validate()
        requireUniqueNumber(request.tableNumber, "create")
        requireLocationType(request.locationTypeId)
        return tableRepository.create(
            RTableValues(
                tableNumber = request.tableNumber,
                seats = request.seats,
                locationTypeId = request.locationTypeId,
                tableStatus = TableStatus.FREE,
                positionX = request.positionX,
                positionY = request.positionY,
                rotation = request.rotation,
                width = request.width,
                height = request.height,
                assignmentPriority = request.assignmentPriority,
            ),
        )
    }

    /**
     * Validates [request], merges its non-null fields into stored table [id] and writes the result whole; `null`
     * when [id] is unknown. A `null` field keeps the stored value. Runs inside the caller's transaction.
     *
     * @throws IllegalArgumentException on an invalid request, a duplicate table number or an unknown status
     * @throws NoSuchElementException when a given location type is unknown
     */
    private fun updateRecord(
        id: Long,
        request: RTableDto.UpdateRTableRequestDto,
    ): RTableRecord? {
        request.validate()
        val current = tableRepository.findById(id)
        if (current == null) {
            logger.warn("Table not found for update with id: {}", id)
            return null
        }
        val tableNumber = request.tableNumber ?: current.tableNumber
        if (tableNumber != current.tableNumber) requireUniqueNumber(tableNumber, "update")
        request.locationTypeId?.let(::requireLocationType)
        val values =
            RTableValues(
                tableNumber = tableNumber,
                seats = request.seats ?: current.seats,
                locationTypeId = request.locationTypeId ?: current.locationTypeId,
                tableStatus = request.getTableStatus() ?: current.tableStatus,
                positionX = request.positionX ?: current.positionX,
                positionY = request.positionY ?: current.positionY,
                rotation = request.rotation ?: current.rotation,
                width = request.width ?: current.width,
                height = request.height ?: current.height,
                assignmentPriority = request.assignmentPriority ?: current.assignmentPriority,
            )
        return tableRepository.update(id, values)
    }

    private fun requireUniqueNumber(
        tableNumber: String,
        action: String,
    ) {
        if (tableRepository.findByNumber(tableNumber) != null) {
            logger.warn("Attempt to {} table with duplicate number: {}", action, tableNumber)
            throw IllegalArgumentException("Duplicate table number: $tableNumber")
        }
    }

    private fun requireLocationType(locationTypeId: Long) {
        locationTypes.getById(locationTypeId) ?: throw NoSuchElementException("LocationType not found: $locationTypeId")
    }

    override suspend fun searchTables(
        query: String,
        limit: Int,
        includeInactive: Boolean,
    ): RTableDto.RTableListResponseDto =
        tx.run {
            val tables = responses.toResponses(tableRepository.search(query, limit, includeInactive))
            logger.debug("searchTables: returned {} tables for query={}", tables.size, query)
            RTableDto.RTableListResponseDto(
                tables = tables,
                totalCount = tables.size,
                returnedCount = tables.size,
                appliedFilters =
                    RTableDto.FilterInfo(
                        status = null,
                        type = null,
                        limit = limit,
                        offset = null,
                    ),
            )
        }

    @OptIn(kotlin.time.ExperimentalTime::class)
    override suspend fun requestBilling(
        tableId: Long,
        requestingEmployeeId: String,
    ) {
        val (ownerEmployeeId, billingRequest) =
            tx.run {
                val requestingEmployee =
                    employees.getEmployeeById(UUID.fromString(requestingEmployeeId))
                        ?: throw employeeNotFound(requestingEmployeeId)
                // No bill is registered under the station account, so it may not ask for one either
                // (OS-b) — checked before the table is read. This retires the station path the
                // 2026-09-14 ownership amendment routed through here. Attribution, not device: a
                // person's own login on the station device asks like anywhere else.
                // `requestedByStation` below stays for rows raised before.
                requireMayBillAs(requestingEmployee.role)
                val table = tableRepository.findById(tableId) ?: throw tableNotFound(tableId)
                val session =
                    table.currentSession ?: throw PosException(
                        PosErrorCode.TABLE_HAS_NO_SESSION,
                        HttpStatusCode.Conflict,
                        "Table $tableId has no active session",
                    )
                val ownerId = session.employeeId.toString()
                ownerId to
                    NotificationDto.BillingRequestNotificationDto(
                        timestamp =
                            kotlin.time.Clock.System
                                .now()
                                .toString(),
                        tableId = tableId,
                        tableNumber = table.tableNumber,
                        requestingEmployeeNumber = requestingEmployee.employeeNumber,
                        // Decided here because this is the one place the requesting employee row is
                        // already read, so the flag costs no extra query. The username is the only
                        // sound test for the shared device account — TerminalEmployee documents why
                        // its role and its employee number are not.
                        requestedByStation = TerminalEmployee.isDeviceAccount(requestingEmployee.username),
                    )
            }

        NotificationService.notifyBillingRequest(
            billingRequest = billingRequest,
            targetEmployeeId = ownerEmployeeId,
        )
    }

    private fun buildImportMessage(
        successCount: Int,
        errorCount: Int,
        skippedCount: Int,
    ): String {
        val parts = mutableListOf<String>()
        if (successCount > 0) parts.add("$successCount imported")
        if (skippedCount > 0) parts.add("$skippedCount skipped (duplicates)")
        if (errorCount > 0) parts.add("$errorCount failed")
        return if (parts.isEmpty()) {
            "No tables processed"
        } else {
            "TABLE: ${parts.joinToString(", ")}"
        }
    }

    override suspend fun getCombinablePartners(tableId: Long): List<Long> =
        tx.run {
            tableRepository.findById(tableId) ?: throw tableNotFound(tableId)
            combinableTablesRepository.getPartners(tableId)
        }

    override suspend fun setCombinablePartners(
        tableId: Long,
        partnerIds: List<Long>,
    ): List<Long> =
        tx.run(write = true) {
            val table = tableRepository.findById(tableId) ?: throw tableNotFound(tableId)
            if (!table.isActive) {
                throw validationFailed("Table ${table.tableNumber} is not active")
            }
            if (table.isVirtual) {
                throw validationFailed("Virtual tables cannot be combined")
            }

            for (partnerId in partnerIds) {
                if (partnerId == tableId) {
                    throw validationFailed("Cannot combine table with itself")
                }
                val partner = tableRepository.findById(partnerId) ?: throw tableNotFound(partnerId)
                if (!partner.isActive) {
                    throw validationFailed("Partner table ${partner.tableNumber} is not active")
                }
                if (partner.isVirtual) {
                    throw validationFailed("Virtual table ${partner.tableNumber} cannot be combined")
                }
            }

            combinableTablesRepository.setPartners(tableId, partnerIds)
            combinableTablesRepository.getPartners(tableId)
        }

    override suspend fun getAllCombinablePairs(): List<Pair<Long, Long>> =
        tx.run {
            combinableTablesRepository.getAll()
        }

    override suspend fun setAllCombinablePairs(pairs: List<Pair<Long, Long>>): List<Pair<Long, Long>> =
        tx.run(write = true) {
            val partnerMap = mutableMapOf<Long, MutableList<Long>>()
            for ((a, b) in pairs) {
                partnerMap.getOrPut(a) { mutableListOf() }.add(b)
                partnerMap.getOrPut(b) { mutableListOf() }.add(a)
            }

            val existingPairs = combinableTablesRepository.getAll()
            val existingTableIds = (existingPairs.map { it.first } + existingPairs.map { it.second }).toSet()

            val newTableIds = partnerMap.keys
            for (tableId in existingTableIds) {
                if (tableId !in newTableIds) {
                    combinableTablesRepository.removeAllForTable(tableId)
                }
            }

            for ((tableId, partners) in partnerMap) {
                combinableTablesRepository.setPartners(tableId, partners.distinct())
            }

            combinableTablesRepository.getAll()
        }

    /** Must run inside a transaction, before any write of the table. Refuses to change or delete a system table (the virtual VOUCHER table). */
    private fun requireNotSystemTable(
        id: Long,
        action: String,
    ) {
        val existing = tableRepository.findById(id) ?: throw tableNotFound(id)
        if (existing.isSystem) {
            throw SystemRecordGuard.protectedRecord("Table", existing.tableNumber, action)
        }
    }

    private fun tableNotFound(id: Long) =
        PosException(
            PosErrorCode.TABLE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Table $id not found",
        )

    private fun employeeNotFound(idOrNumber: String) =
        PosException(
            PosErrorCode.EMPLOYEE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Employee '$idOrNumber' not found",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )

    private fun terminalCannotOwnSession(employee: EmployeeRecord) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            "Terminal account ${employee.employeeNumber} cannot own a table session",
        )
}

/** `table_session.note` is `varchar(500)`. */
private const val SESSION_NOTE_MAX = 500

/** A table transfer's response and the table cards to send after its commit. */
private typealias TransferOutcome = Pair<RTableDto.TransferTableResponseDto, List<NotificationDto.TableStatusUpdateDto>>
