package org.example.project.features.bill.domain.models

import org.example.project.core.domain.dto.websocket.NotificationDto

/**
 * A sale written on its transaction, for what runs after the commit: its id and number, its [signing], and the table
 * [card] to announce (null when the sale's table is a counter location or the session was left alone).
 */
data class WrittenBill(
    val billId: Long,
    val billNumber: String,
    val signing: BillSigning,
    val card: NotificationDto.TableStatusUpdateDto?,
)
