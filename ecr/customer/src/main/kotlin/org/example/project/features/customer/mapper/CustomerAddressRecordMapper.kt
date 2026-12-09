package org.example.project.features.customer.mapper

import org.example.project.core.domain.dto.customer.CustomerAddressDto
import org.example.project.features.customer.domain.models.CustomerAddressRecord

/** Converts a [CustomerAddressRecord] to its API response; coordinates print at the stored scale. */
fun CustomerAddressRecord.toResponse(): CustomerAddressDto.CustomerAddressResponseDto =
    CustomerAddressDto.CustomerAddressResponseDto(
        id = id.toString(),
        customerId = customerId.toString(),
        addressType = addressType,
        isDefault = isDefault,
        street = street,
        houseNumber = houseNumber,
        apartment = apartment,
        postalCode = postalCode,
        city = city,
        state = state,
        country = country,
        additionalInfo = additionalInfo,
        latitude = latitude?.toPlainString(),
        longitude = longitude?.toPlainString(),
        formattedAddress = formattedAddress,
        shortAddress = shortAddress,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

/** Converts a [CustomerAddressRecord] to the lightweight summary a session response carries. */
fun CustomerAddressRecord.toSummary(): CustomerAddressDto.CustomerAddressSummaryDto =
    CustomerAddressDto.CustomerAddressSummaryDto(
        id = id.toString(),
        addressType = addressType,
        isDefault = isDefault,
        shortAddress = shortAddress,
        city = city,
        country = country,
    )
