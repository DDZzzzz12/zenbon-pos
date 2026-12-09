package org.example.project.features.bill.domain.models

import org.example.project.core.domain.enums.bill.StornoReason

/**
 * The relation links bill [id] holds itself: the original a Storno reverses ([deletedBillId]), the original a
 * Neubuchung rebooks ([rebooksBillId]), the invoice a clearing settles ([clearsSalesInvoiceId]), and the Storno text
 * and category ([deletingReason] is set on a stornoed original and on its Storno Beleg alike).
 */
data class BillOwnLinks(
    val id: Long,
    val deletedBillId: Long?,
    val rebooksBillId: Long?,
    val clearsSalesInvoiceId: Long?,
    val deletingReason: String?,
    val stornoReason: StornoReason?,
)
