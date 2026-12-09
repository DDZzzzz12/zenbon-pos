package org.example.project.features.customer.domain.models

/** What a customer create needs; the repository adds the id, the active flag and the timestamps. */
data class NewCustomer(
    val customerNumber: String,
    val firstName: String,
    val lastName: String,
    val email: String?,
    val phone: String?,
    val notes: String?,
    val marketingConsent: Boolean,
    val dataProcessingConsent: Boolean,
)
