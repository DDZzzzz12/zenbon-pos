/**
 * Implementation of TableSessionService.
 *
 * Throws [PosException] on errors. Migrated from Result<T, Error> in Stage B Batch 10.
 *
 * Note: the list-style getters (getAllSessions, getSessionById) keep their legacy
 * null-on-failure semantics: those are non-error pathways.
 */
package org.example.project.features.table.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.table.TableSessionDto
import org.example.project.core.domain.enums.employee.isTerminal
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.customer.domain.repository.CustomerAddressRepository
import org.example.project.features.customer.domain.repository.CustomerRepository
import org.example.project.features.customer.mapper.toResponse
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.table.domain.models.RTableRecord
import org.example.project.features.table.domain.models.TableSessionFilter
import org.example.project.features.table.domain.models.TableSessionRecord
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.table.domain.service.TableSessionService
import org.example.project.features.table.mapper.TableSessionResponses
import org.example.project.infrastructure.errors.PosException
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Session reads, the customer assignment and the repair run on records in one transaction each; the repair reopens
 * sessions through [TableSessionLifecycle] and moves order lines through [OrderItemRepository].
 */
class TableSessionServiceImpl(
    private val sessions: TableSessionRepository,
    private val tables: RTableRepository,
    private val orderItems: OrderItemRepository,
    private val employees: EmployeeRepository,
    private val lifecycle: TableSessionLifecycle,
    private val customers: CustomerRepository,
    private val addresses: CustomerAddressRepository,
    private val responses: TableSessionResponses,
    private val tx: Transactor,
) : TableSessionService {
    private val logger = LoggerFactory.getLogger(TableSessionServiceImpl::class.java)

    override suspend fun getAllSessions(
        limit: Int,
        offset: Int,
        tableId: Long?,
        employeeId: UUID?,
        completed: Boolean?,
        startDate: LocalDateTime?,
        endDate: LocalDateTime?,
    ): List<TableSessionDto.TableSessionResponseDto>? =
        try {
            tx.run {
                val records = sessions.list(TableSessionFilter(tableId, employeeId, completed, startDate, endDate), limit, offset)
                logger.debug(
                    "Retrieved {} sessions with filters: tableId={}, employeeId={}, completed={}",
                    records.size,
                    tableId,
                    employeeId,
                    completed,
                )
                responses.toResponses(records)
            }
        } catch (e: Exception) {
            logger.error("getAllSessions: error getting all sessions", e)
            null
        }

    override suspend fun getCustomerAndAddressBySessionId(sessionId: Long): TableSessionDto.SessionCustomerDto =
        tx.run {
            val session = sessions.findById(sessionId) ?: throw sessionNotFound(sessionId)
            TableSessionDto.SessionCustomerDto(
                isDelivery = session.delivery,
                customer = session.customerId?.let(customers::findById)?.toResponse(),
                deliveryAddress = session.deliveryAddressId?.let(addresses::findById)?.toResponse(),
            )
        }

    override suspend fun getSessionById(id: Long): TableSessionDto.TableSessionResponseDto? =
        try {
            tx.run {
                val record = sessions.findById(id)
                if (record == null) logger.warn("Session not found with id: $id")
                record?.let(responses::toResponse)
            }
        } catch (e: Exception) {
            logger.error("getSessionById: error getting session by id={}", id, e)
            null
        }

    override suspend fun assignCustomerAndAddress(
        sessionId: Long,
        request: TableSessionDto.AssignCustomerAndAddressRequestDto,
    ): TableSessionDto.TableSessionResponseDto {
        try {
            request.validate()
        } catch (e: IllegalArgumentException) {
            throw validationFailed(e.message ?: "Invalid request")
        }

        val customerId = UUID.fromString(request.customerId)
        val deliveryAddressId = request.deliveryAddressId?.let { UUID.fromString(it) }

        return tx.run(write = true) {
            logger.debug("Assigning customer $customerId to session $sessionId (delivery: ${request.isDelivery})")
            val session = sessions.findById(sessionId) ?: throw sessionNotFound(sessionId)
            if (session.completed) {
                logger.warn("Cannot assign customer to completed session $sessionId")
                throw sessionClosed("Cannot assign customer to a completed session")
            }
            customers.findById(customerId) ?: throw notFound("Customer not found: $customerId")
            if (request.isDelivery) assignDeliveryAddress(sessionId, customerId, deliveryAddressId)
            sessions.assignCustomer(sessionId, customerId, request.isDelivery, request.deliveryPhoneNumber)

            logger.info(
                "assignCustomerAndAddress: assigned customer {} to session {} (delivery: {})",
                customerId,
                sessionId,
                request.isDelivery,
            )
            reread(sessionId)
        }
    }

    /**
     * Validates and writes the delivery address of a delivery assignment; runs inside the caller's transaction.
     *
     * @throws IllegalArgumentException when no address is given or it belongs to another customer
     * @throws PosException 404 when the address does not exist
     */
    private fun assignDeliveryAddress(
        sessionId: Long,
        customerId: UUID,
        deliveryAddressId: UUID?,
    ) {
        if (deliveryAddressId == null) {
            logger.warn("Delivery address required for delivery session")
            throw IllegalArgumentException("Delivery address is required for delivery sessions")
        }
        val address = addresses.findById(deliveryAddressId) ?: throw notFound("Address not found: $deliveryAddressId")
        if (address.customerId != customerId) {
            logger.warn("Address $deliveryAddressId does not belong to customer $customerId")
            throw IllegalArgumentException("Delivery address does not belong to the specified customer")
        }
        sessions.setDeliveryAddress(sessionId, deliveryAddressId)
    }

    override suspend fun removeCustomerAndAddress(sessionId: Long): TableSessionDto.TableSessionResponseDto =
        tx.run(write = true) {
            val session = sessions.findById(sessionId) ?: throw sessionNotFound(sessionId)
            if (session.completed) {
                logger.warn("Cannot modify completed session $sessionId")
                throw sessionClosed("Cannot modify a completed session")
            }
            sessions.clearCustomer(sessionId)
            logger.info("removeCustomerAndAddress: removed customer assignment from session {}", sessionId)
            reread(sessionId)
        }

    /**
     * Heals every table that points at a completed session, in one write transaction on records. The candidates
     * are read first; each is then locked ascending by id (`RTableRepository.lockRow`, TABLE before SESSION) and
     * re-read, so a table a concurrent writer healed or reopened meanwhile is left alone. Per table: no OPEN line
     * left clears the pointer (FREE); a terminal-owned stranded session is skipped for a manager; otherwise the
     * OPEN lines and their orders move onto a fresh session of the old owner, which occupies the table.
     */
    override suspend fun repairCompletedButCurrentSessions(): TableSessionDto.SessionRepairResultDto =
        tx.run(write = true) {
            var clearedDanglingPointers = 0
            var reopenedSessions = 0
            var movedOpenItems = 0
            var skippedTerminalOwned = 0

            // Select every table that still references a session, then keep only the
            // corrupt ones (currentSession completed). This catches BOTH variants:
            // OCCUPIED-with-completed-session AND FREE-but-dangling-pointer.
            val candidates = tables.tableIdsWithCurrentSession().sorted().filter { isCorrupt(it) }

            for (tableId in candidates) {
                if (!tables.lockRow(tableId)) continue
                val table = tables.findById(tableId) ?: continue
                val old = table.currentSession?.takeIf { it.completed } ?: continue
                val openItems = orderItems.bySession(old.id, ItemStatus.OPEN)
                val owner by lazy { checkNotNull(employees.getEmployeeById(old.employeeId)) { "session ${old.id} owner is missing" } }

                if (openItems.isEmpty()) {
                    // No un-billed work — just clear the dangling pointer (frees the table).
                    tables.reset(table.id)
                    clearedDanglingPointers++
                } else if (owner.role.isTerminal()) {
                    // Spec 2026-09-14 §4.2: a terminal account never owns a new session, which the lifecycle's
                    // getOrCreate would refuse; skip the table (left for a manager) rather than re-open it for a
                    // terminal account. Only dev databases from before the station-ownership change can hold such
                    // a session.
                    logger.warn(
                        "repairCompletedButCurrentSessions: skipped table {}: stranded session {} is owned by a terminal account",
                        table.tableNumber,
                        old.id,
                    )
                    skippedTerminalOwned++
                } else {
                    // Policy A: move OPEN items onto a fresh active session and re-occupy.
                    val fresh = reopen(table, owner)
                    orderItems.moveToSession(openItems.map { it.id }, fresh, transferred = false)
                    orderItems.moveOrdersToSession(openItems.mapNotNull { it.orderId }, fresh)
                    movedOpenItems += openItems.size
                    reopenedSessions++
                }
            }

            logger.warn(
                "repairCompletedButCurrentSessions: cleared {} dangling pointer(s), " +
                    "reopened {} session(s), moved {} OPEN item(s), skipped {} terminal-owned session(s)",
                clearedDanglingPointers,
                reopenedSessions,
                movedOpenItems,
                skippedTerminalOwned,
            )

            TableSessionDto.SessionRepairResultDto(
                clearedDanglingPointers = clearedDanglingPointers,
                reopenedSessions = reopenedSessions,
                movedOpenItems = movedOpenItems,
            )
        }

    /** Whether table [tableId] points at a completed session. Needs the caller's transaction. */
    private fun isCorrupt(tableId: Long): Boolean = tables.findById(tableId)?.currentSession?.completed == true

    /**
     * The open session [table] is re-occupied by: a new one owned by [owner] ([TableSessionLifecycle.getOrCreate]),
     * or an open session already on the table, which the table is then pointed at too. Returns its id.
     */
    private fun reopen(
        table: RTableRecord,
        owner: EmployeeRecord,
    ): Long {
        val (created, session) = lifecycle.getOrCreate(table, owner)
        if (!created) tables.occupy(table.id, session.id)
        return session.id
    }

    /** The session's response after a write in the same transaction. */
    private fun reread(sessionId: Long): TableSessionDto.TableSessionResponseDto {
        val record: TableSessionRecord = checkNotNull(sessions.findById(sessionId)) { "Session $sessionId vanished after its write" }
        return responses.toResponse(record)
    }

    private fun sessionNotFound(id: Long) =
        PosException(
            PosErrorCode.TABLE_HAS_NO_SESSION,
            HttpStatusCode.NotFound,
            "Table session $id not found",
        )

    private fun sessionClosed(msg: String) =
        PosException(
            PosErrorCode.SESSION_ALREADY_CLOSED,
            HttpStatusCode.Conflict,
            msg,
        )

    private fun notFound(msg: String) =
        PosException(
            PosErrorCode.RESOURCE_NOT_FOUND,
            HttpStatusCode.NotFound,
            msg,
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
