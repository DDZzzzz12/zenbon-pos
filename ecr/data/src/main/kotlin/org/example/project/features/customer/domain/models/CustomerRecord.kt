package org.example.project.features.customer.domain.models

import kotlinx.datetime.LocalDateTime
import java.util.UUID

/** A `customers` row as the repository returns it: plain values, no session or lazy loading. */
data class CustomerRecord(
    val id: UUID,
    val customerNumber: String,
    val firstName: String,
    val lastName: String,
    val email: String?,
    val phone: String?,
    val notes: String?,
    val marketingConsent: Boolean,
    val dataProcessingConsent: Boolean,
    val lastPurchaseAt: LocalDateTime?,
    val isActive: Boolean,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
) {
    /** First and last name, as [Customer.fullName] spells it. */
    val fullName: String get() = "$firstName $lastName"
}
