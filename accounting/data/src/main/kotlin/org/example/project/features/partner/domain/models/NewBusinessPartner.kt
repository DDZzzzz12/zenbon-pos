package org.example.project.features.partner.domain.models

/**
 * A party to create. Raw values: the repository canonicalises the VAT id and tax number (blank → null)
 * and derives `normalized_name` from [name].
 */
data class NewBusinessPartner(
    val shopId: Long,
    val name: String,
    val legalName: String? = null,
    val vatId: String? = null,
    val taxNumber: String? = null,
    val street: String? = null,
    val zip: String? = null,
    val city: String? = null,
    val country: String? = null,
    val email: String? = null,
    val phone: String? = null,
)
