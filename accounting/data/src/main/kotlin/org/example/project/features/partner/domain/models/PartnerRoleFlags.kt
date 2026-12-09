package org.example.project.features.partner.domain.models

/** Which accounting roles a party carries: a `supplier` row (creditor) and/or a `debtor` row. */
data class PartnerRoleFlags(
    val hasCreditorRole: Boolean,
    val hasDebtorRole: Boolean,
) {
    companion object {
        /** A party with neither role. */
        val NONE = PartnerRoleFlags(hasCreditorRole = false, hasDebtorRole = false)
    }
}
