package org.example.project.features.zBon.domain

/**
 * A payment type as the closing's drawer derivation keys its tender: the `payment_type` id and its name, the two
 * fields the CASH_SALE aggregate's lines read (`paymentTypeId`, the "TE:Unbare Zahlung: <name>" text). Two keys are
 * equal when both fields are, which groups exactly as the entity did (one name per id).
 */
data class PaymentTypeKey(
    val id: Long,
    val name: String,
)
