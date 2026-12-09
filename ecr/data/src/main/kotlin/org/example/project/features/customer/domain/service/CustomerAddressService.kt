package org.example.project.features.customer.domain.service

import org.example.project.core.domain.dto.customer.CustomerAddressDto
import java.util.UUID

/**
 * Service interface for CustomerAddress business logic operations.
 *
 * Throws [org.example.project.infrastructure.errors.PosException] on errors;
 * the global StatusPages handler converts to application/problem+json.
 */
interface CustomerAddressService {
    /**
     * Creates a new customer address with validation.
     */
    suspend fun createAddress(request: CustomerAddressDto.CreateCustomerAddressRequestDto): CustomerAddressDto.CustomerAddressResponseDto

    /**
     * Retrieves all addresses for a specific customer.
     */
    suspend fun getAddressesByCustomerId(
        customerId: UUID,
        addressType: String? = null,
    ): List<CustomerAddressDto.CustomerAddressResponseDto>

    /**
     * Retrieves all addresses with optional pagination.
     */
    suspend fun getAllAddresses(
        limit: Int = 50,
        offset: Int = 0,
    ): List<CustomerAddressDto.CustomerAddressResponseDto>
}
