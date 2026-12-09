package org.example.project.features.kassenbuch.domain.models

import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval

/** A cash book to create: active, sort order 0, no signing terminal, stamped with the repository's clock. */
data class NewCashBook(
    val shopId: Long,
    val name: String,
    val isFiscal: Boolean,
    val datevAccount: String,
    val kost1: String?,
    val kost2: String?,
    val closeInterval: CashBookCloseInterval,
)
