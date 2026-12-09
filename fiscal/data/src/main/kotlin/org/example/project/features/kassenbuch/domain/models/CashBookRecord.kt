package org.example.project.features.kassenbuch.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval

/**
 * A `cash_book` row: one physical cash location of shop [shopId] whose balance is tracked on its own. At most one book
 * per shop is [isFiscal] (the Ladenkasse); [signingTerminalId] is the till that signs its closing movements, null when
 * the calling till signs.
 */
data class CashBookRecord(
    val id: Long,
    val shopId: Long,
    val name: String,
    val isFiscal: Boolean,
    val datevAccount: String,
    val kost1: String?,
    val kost2: String?,
    val closeInterval: CashBookCloseInterval,
    val isActive: Boolean,
    val sortOrder: Int,
    val signingTerminalId: Long?,
    val createdAt: LocalDateTime,
)
