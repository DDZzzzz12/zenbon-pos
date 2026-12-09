package org.example.project.features.debtor.domain.models

import org.example.project.core.domain.enums.salesinvoice.EInvoiceFormatPreference
import org.example.project.features.partner.domain.models.NewBusinessPartner

/**
 * A debtor to create together with a **new** [party], in one write; the role's shop is the party's. Raw values:
 * the party goes through the one party canonicalisation, the role's text fields are trimmed with blank → null,
 * and blank [notes] are stored as null.
 */
data class NewDebtor(
    val party: NewBusinessPartner,
    val debtorNo: String? = null,
    val paymentTermsDays: Int? = null,
    val defaultRevenueAccountNo: String? = null,
    val defaultBuCode: String? = null,
    val einvoiceFormat: EInvoiceFormatPreference = EInvoiceFormatPreference.NONE,
    val notes: String? = null,
)
