package org.example.project.features.partner.domain.models

/**
 * The identity columns of a party, as an edit sets them. Raw values, canonicalised by the repository the
 * same way [NewBusinessPartner] is.
 */
data class PartnerIdentityChange(
    val name: String,
    val legalName: String?,
    val vatId: String?,
    val taxNumber: String?,
    val street: String?,
    val zip: String?,
    val city: String?,
    val country: String?,
    val email: String?,
    val phone: String?,
)
