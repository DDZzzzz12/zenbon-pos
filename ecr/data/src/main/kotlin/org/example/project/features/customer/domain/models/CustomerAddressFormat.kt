package org.example.project.features.customer.domain.models

/** The one spelling of a customer address, shared by the [CustomerAddress] entity and [CustomerAddressRecord]. */
object CustomerAddressFormat {
    /** `Street HouseNumber, Apartment, PostalCode City, State, Country`; apartment and state only when present. */
    fun full(
        street: String,
        houseNumber: String,
        apartment: String?,
        postalCode: String,
        city: String,
        state: String?,
        country: String,
    ): String {
        val parts = mutableListOf("$street $houseNumber")
        apartment?.let { parts.add(it) }
        parts.add("$postalCode $city")
        state?.let { parts.add(it) }
        parts.add(country)
        return parts.joinToString(", ")
    }

    /** `Street HouseNumber, City`. */
    fun short(
        street: String,
        houseNumber: String,
        city: String,
    ): String = "$street $houseNumber, $city"
}
