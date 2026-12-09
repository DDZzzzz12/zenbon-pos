package org.example.project.features.debtor.domain.models

import org.example.project.core.domain.enums.salesinvoice.EInvoiceFormatPreference

/** The debtor-role columns, as an edit sets them (a full replace). Text fields are trimmed with blank → null. */
data class DebtorRoleChange(
    val debtorNo: String?,
    val paymentTermsDays: Int?,
    val defaultRevenueAccountNo: String?,
    val defaultBuCode: String?,
    val notes: String?,
    val isActive: Boolean,
    val einvoiceFormat: EInvoiceFormatPreference,
)
