package org.example.project.features.customer.domain.models

import org.example.project.money.Decimal
import java.util.UUID

/** What an address create needs; the repository adds the id and the timestamps. */
data class NewCustomerAddress(
    val customerId: UUID,
    val addressType: String,
    val isDefault: Boolean,
    val street: String,
    val houseNumber: String,
    val apartment: String?,
    val postalCode: String,
    val city: String,
    val state: String?,
    val country: String,
    val additionalInfo: String?,
    val latitude: Decimal?,
    val longitude: Decimal?,
)
