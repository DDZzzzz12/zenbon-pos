package org.example.project.features.table.mapper

import org.example.project.core.domain.dto.table.TableSessionDto
import org.example.project.features.customer.domain.repository.CustomerAddressRepository
import org.example.project.features.customer.domain.repository.CustomerRepository
import org.example.project.features.customer.mapper.toSummary
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.table.domain.models.TableSessionRecord

/**
 * Builds session responses from records in three batched reads: the owners' employee numbers (one
 * `employeeNumbersByIds`), the assigned customers (one `findByIds`) and the delivery addresses (one
 * `findByIds`). Runs inside the caller's transaction. Equal, field by field, to the entity
 * `TableSession.toResponse()` the lifecycle paths still use.
 */
class TableSessionResponses(
    private val employees: EmployeeRepository,
    private val customers: CustomerRepository,
    private val addresses: CustomerAddressRepository,
) {
    fun toResponses(records: List<TableSessionRecord>): List<TableSessionDto.TableSessionResponseDto> {
        if (records.isEmpty()) return emptyList()
        val numbers = employees.employeeNumbersByIds(records.map { it.employeeId }.distinct())
        val customersById = customers.findByIds(records.mapNotNull { it.customerId }).associateBy { it.id }
        val addressesById = addresses.findByIds(records.mapNotNull { it.deliveryAddressId }).associateBy { it.id }
        return records.map { record ->
            TableSessionDto.TableSessionResponseDto(
                id = record.id,
                tableNumber = record.tableNumber,
                employeeId = record.employeeId.toString(),
                employeeNumber =
                    checkNotNull(numbers[record.employeeId]) {
                        "session ${record.id} is owned by missing employee ${record.employeeId}"
                    },
                startTime = record.startTime,
                endTime = record.endTime,
                completed = record.completed,
                isDelivery = record.delivery,
                customer = record.customerId?.let { customersById[it] }?.toSummary(),
                deliveryAddress = record.deliveryAddressId?.let { addressesById[it] }?.toSummary(),
                isTraining = record.isTraining,
            )
        }
    }

    fun toResponse(record: TableSessionRecord): TableSessionDto.TableSessionResponseDto = toResponses(listOf(record)).single()
}
