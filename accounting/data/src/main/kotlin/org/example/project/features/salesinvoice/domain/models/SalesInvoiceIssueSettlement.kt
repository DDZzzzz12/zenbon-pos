package org.example.project.features.salesinvoice.domain.models

import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import java.math.BigDecimal

/**
 * What issuing writes onto the invoice besides its number: the [revenueOrigin] re-derived from the bill, the BT-113
 * [prepaidAmount] / BT-115 [amountDue] split with the residual [openAmount] it starts from, the payment [notes] rewritten
 * from that split, the [paymentReference] (the number, the AR matcher's anchor) and the [tseQrCodePayload] a
 * pre-payload draft is completed with. Every value is written as given, so a field the issue does not change carries
 * its current value.
 */
data class SalesInvoiceIssueSettlement(
    val revenueOrigin: RevenueOrigin,
    val prepaidAmount: BigDecimal?,
    val amountDue: BigDecimal?,
    val openAmount: BigDecimal?,
    val notes: String?,
    val paymentReference: String?,
    val tseQrCodePayload: String?,
)
