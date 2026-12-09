package org.example.project.features.order.data.service

/**
 * The arguments of one item transfer as `OrderItemServiceImpl.transferOrderItems` received them: the lines [item]
 * moved from table [currentTableId] to table [targetTableId] by [employeeId] for [reason]; the owner of a session the
 * transfer opens follows [ownerBasisEmployeeId].
 */
internal data class ItemTransferRequest(
    val item: List<Long>,
    val employeeId: String,
    val targetTableId: Long,
    val currentTableId: Long,
    val reason: String?,
    val ownerBasisEmployeeId: String,
)
