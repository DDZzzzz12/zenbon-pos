package org.example.project.features.bill.data.service

import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.table.TableSessionDto
import org.example.project.core.utils.durationBetween
import org.example.project.core.utils.formatHumanReadable
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.service.BillInvoiceLink
import org.example.project.features.bill.domain.service.BillSummaries
import org.example.project.features.bill.mapper.BillRelationLoader
import org.example.project.features.bill.mapper.BillViews
import org.example.project.features.bill.mapper.summaryDtosOf
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.employee.mapper.toInfoDto
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import java.util.UUID

/**
 * [BillSummaries] over the bill mappers and the table-session records; runs in the caller's transaction. A list of
 * bills is summarised from batched reads ([BillViews], [BillRelationLoader]), never one bill at a time.
 */
class MapperBillSummaries(
    private val invoices: BillInvoiceLink,
    private val relations: BillRelationLoader,
    private val views: BillViews,
    private val bills: BillRepository,
    private val sessions: TableSessionRepository,
    private val employees: EmployeeRepository,
    private val orders: OrderRepository,
    private val orderItems: OrderItemRepository,
) : BillSummaries {
    override fun summariesOfIds(billIds: List<Long>): List<BillDto.BillSummaryDto> = summaryDtosOf(billIds, invoices, relations, views)

    /**
     * The session's summary from records: the session row (with its table number), its operator, two counts and its
     * bills, all of them or only [employeeId]'s, oldest first, through [summariesOfIds]. The operator is named by the
     * personnel last name only with [hrNames] (the caller holds `EMPLOYEE_READ`), otherwise by the username: fail closed.
     */
    override fun sessionSummaryOf(
        sessionId: Long,
        employeeId: UUID?,
        hrNames: Boolean,
    ): TableSessionDto.SessionSummaryDto {
        val session = sessions.findById(sessionId) ?: error("Table session $sessionId not found")
        val operator = employees.getEmployeeById(session.employeeId) ?: error("Employee ${session.employeeId} of session $sessionId not found")
        val end = session.endTime
        return TableSessionDto.SessionSummaryDto(
            id = session.id,
            tableNumber = session.tableNumber,
            employeeInfo = operator.toInfoDto(hrLastName = hrNames),
            startTime = session.startTime,
            endTime = end,
            itemCount = orderItems.countBySession(sessionId),
            orderCount = orders.countBySession(sessionId),
            durationMinutes = end?.let { durationBetween(session.startTime, it).formatHumanReadable() },
            bills = summariesOfIds(billIdsOf(sessionId, employeeId)),
            note = session.note,
            isTraining = session.isTraining,
        )
    }

    private fun billIdsOf(
        sessionId: Long,
        employeeId: UUID?,
    ): List<Long> =
        bills
            .bySession(sessionId)
            .filter { employeeId == null || it.employeeId == employeeId }
            .map { it.id }
            .sorted()
}
