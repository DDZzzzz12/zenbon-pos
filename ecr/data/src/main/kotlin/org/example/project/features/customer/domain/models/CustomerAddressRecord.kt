package org.example.project.features.customer.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.money.Decimal
import java.util.UUID

/** A `customer_addresses` row as the repository returns it. Coordinates are exact at the column's scale (8). */
data class CustomerAddressRecord(
    val id: UUID,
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
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
) {
    val formattedAddress: String
        get() = CustomerAddressFormat.full(street, houseNumber, apartment, postalCode, city, state, country)

    val shortAddress: String
        get() = CustomerAddressFormat.short(street, houseNumber, city)
}
