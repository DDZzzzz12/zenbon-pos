package org.example.project.features.table.mapper

import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.money.Decimal
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.toBigDecimal
import java.util.UUID

/**
 * Table status cards (the SSE `table_status_update`) from records: the table row, the owner's employee number
 * (`employeeNumbersByIds`) and the open amount of the session the table points at now (`openAmounts`). Runs
 * inside the caller's transaction, after its writes, so the card shows the committed state; the only card builder
 * (`TableStatusCardsTest` pins it on the cards the deleted entity builder produced). It lives in
 * `:ecr-data` so that the fiscal Z-Bon closing (`ClosingTableRelease`) can build the cards of the sessions it ends.
 */
class TableStatusCards(
    private val tables: RTableRepository,
    private val employees: EmployeeRepository,
) {
    /**
     * The card of table [tableId] in [status], attributed to employee [owner], naming [session] when given.
     * `openAmount` is the exact open total of the table's current session at scale 2, null when it has none or
     * the total is zero or below.
     */
    fun card(
        tableId: Long,
        status: TableStatus,
        owner: UUID,
        session: SessionCardRef?,
    ): NotificationDto.TableStatusUpdateDto {
        val table = checkNotNull(tables.findById(tableId)) { "table $tableId vanished before its card" }
        val ownerNumber = checkNotNull(employees.employeeNumbersByIds(listOf(owner))[owner]) { "card owner $owner is missing" }
        val current = table.currentSession?.id
        val openAmount = current?.let { tables.openAmounts(listOf(it))[it] }
        return NotificationDto.TableStatusUpdateDto(
            timestamp = currentTimeStamp().toString(),
            tableId = table.id,
            tableNumber = table.tableNumber,
            status = status.toString(),
            sessionId = session?.id,
            sessionStartTime = session?.startTime?.toString(),
            employeeId = owner.toString(),
            employeeNumber = ownerNumber,
            isTraining = session?.isTraining ?: false,
            openAmount = openAmount?.let(::printOpenAmount),
        )
    }

    private fun printOpenAmount(total: Decimal): String? = total.takeIf { it > Decimal.ZERO }?.toBigDecimal()?.toDecimalString()
}
