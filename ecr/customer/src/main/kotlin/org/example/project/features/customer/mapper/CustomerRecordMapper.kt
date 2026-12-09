package org.example.project.features.customer.mapper

import org.example.project.core.domain.dto.customer.CustomerDto
import org.example.project.features.customer.domain.models.CustomerRecord

/** Converts a [CustomerRecord] to its API response. */
fun CustomerRecord.toResponse(): CustomerDto.CustomerResponseDto =
    CustomerDto.CustomerResponseDto(
        id = id.toString(),
        customerNumber = customerNumber,
        firstName = firstName,
        lastName = lastName,
        fullName = fullName,
        email = email,
        phone = phone,
        notes = notes,
        marketingConsent = marketingConsent,
        dataProcessingConsent = dataProcessingConsent,
        lastPurchaseAt = lastPurchaseAt,
        isActive = isActive,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

/** Converts a [CustomerRecord] to the lightweight list-view DTO. */
fun CustomerRecord.toSummary(): CustomerDto.CustomerSummaryDto =
    CustomerDto.CustomerSummaryDto(
        id = id.toString(),
        customerNumber = customerNumber,
        fullName = fullName,
        email = email,
        phone = phone,
        isActive = isActive,
    )
