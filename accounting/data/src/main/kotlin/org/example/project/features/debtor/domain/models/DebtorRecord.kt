package org.example.project.features.debtor.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.EInvoiceFormatPreference
import org.example.project.features.partner.domain.models.BusinessPartnerRecord
import java.util.UUID

/**
 * A `debtor` row (the receivable role) together with its [party]: every debtor read joins the party, because
 * identity lives there (one debtor role per party, `idx_debtor_partner_unique`).
 */
data class DebtorRecord(
    val id: Long,
    val shopId: Long,
    val partnerId: Long,
    val customerId: UUID?,
    val debtorNo: String?,
    val defaultRevenueAccountNo: String?,
    val defaultBuCode: String?,
    val paymentTermsDays: Int?,
    val isActive: Boolean,
    val notes: String?,
    val einvoiceFormat: EInvoiceFormatPreference,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime?,
    val party: BusinessPartnerRecord,
)
