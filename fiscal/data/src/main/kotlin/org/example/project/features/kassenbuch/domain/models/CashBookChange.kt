package org.example.project.features.kassenbuch.domain.models

import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval

/** The configurable columns of a cash book, every one written by an update. `is_fiscal` is never among them. */
data class CashBookChange(
    val name: String,
    val datevAccount: String,
    val closeInterval: CashBookCloseInterval,
    val kost1: String?,
    val kost2: String?,
    val isActive: Boolean,
    val sortOrder: Int,
)
