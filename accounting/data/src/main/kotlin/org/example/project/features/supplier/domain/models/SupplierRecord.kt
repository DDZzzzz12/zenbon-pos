package org.example.project.features.supplier.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.features.partner.domain.models.BusinessPartnerRecord

/**
 * A `supplier` row (the creditor role) together with its [party]: every supplier read joins the party,
 * because identity lives there (one creditor role per party, `idx_supplier_partner_unique`).
 */
data class SupplierRecord(
    val id: Long,
    val partnerId: Long,
    val creditorNo: String?,
    val sepaCreditorId: String?,
    val defaultAccountNo: String?,
    val defaultBuCode: String?,
    val defaultCostCenter: String?,
    val paymentTermsDays: Int?,
    val isProvisional: Boolean,
    val isActive: Boolean,
    val notes: String?,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime?,
    val party: BusinessPartnerRecord,
)
