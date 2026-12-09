package org.example.project.features.salesinvoice.data.service

/**
 * What the clearing bill's signing needs once its transaction committed: the bill, its number, the Kassenbeleg
 * payload built from its stored rows and the TSE client of the till that took the payment.
 */
data class ClearingBillSigning(
    val billId: Long,
    val billNumber: String,
    val processData: String,
    val clientId: String,
)
