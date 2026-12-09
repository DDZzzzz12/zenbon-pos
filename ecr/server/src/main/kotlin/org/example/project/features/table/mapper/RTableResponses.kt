package org.example.project.features.table.mapper

import org.example.project.core.domain.dto.table.RTableDto
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.table.domain.models.RTableRecord
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.money.Decimal
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.toBigDecimal

/**
 * Builds table responses from records in two batched reads: the current sessions' owner numbers (one
 * `employeeNumbersByIds`) and their open amounts (one `openAmounts`). Runs inside the caller's transaction.
 *
 * `openAmount` is the current session's exact open total printed at scale 2 (`toDecimalString`, as before),
 * null when the table has no session or the total is zero or below (a numeric comparison).
 */
class RTableResponses(
    private val tables: RTableRepository,
    private val employees: EmployeeRepository,
) {
    fun toResponses(records: List<RTableRecord>): List<RTableDto.RTableResponseDto> {
        val sessions = records.mapNotNull { it.currentSession }
        val numbers = employees.employeeNumbersByIds(sessions.map { it.employeeId }.distinct())
        val openAmounts = tables.openAmounts(sessions.map { it.id })
        return records.map { record ->
            val session = record.currentSession
            record.toResponse(
                currentEmployeeNumber = session?.let { numbers[it.employeeId] },
                openAmount = session?.let { openAmounts[it.id] }?.let(::printOpenAmount),
            )
        }
    }

    fun toResponse(record: RTableRecord): RTableDto.RTableResponseDto = toResponses(listOf(record)).single()

    private fun printOpenAmount(total: Decimal): String? = total.takeIf { it > Decimal.ZERO }?.toBigDecimal()?.toDecimalString()
}
