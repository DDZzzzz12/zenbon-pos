package org.example.project.features.supplier.domain.models

import org.example.project.features.partner.domain.models.NewBusinessPartner

/** A creditor to create together with its [party], in one write. Role fields are stored as given. */
data class NewSupplier(
    val party: NewBusinessPartner,
    val isProvisional: Boolean = false,
    val creditorNo: String? = null,
    val sepaCreditorId: String? = null,
    val defaultAccountNo: String? = null,
    val defaultBuCode: String? = null,
    val defaultCostCenter: String? = null,
    val paymentTermsDays: Int? = null,
    val notes: String? = null,
)
