package org.example.project.features.supplier.domain.models

/** The creditor-role columns, as an edit sets them. Stored as given. */
data class SupplierRoleChange(
    val creditorNo: String?,
    val sepaCreditorId: String?,
    val defaultAccountNo: String?,
    val defaultBuCode: String?,
    val defaultCostCenter: String?,
    val paymentTermsDays: Int?,
    val notes: String?,
    val isActive: Boolean,
    val isProvisional: Boolean,
)
