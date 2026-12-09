package org.example.project.features.customer.domain.service

import org.example.project.core.domain.dto.customer.CustomerDto
import java.util.UUID

/**
 * Service interface for Customer business logic operations.
 *
 * Throws [org.example.project.infrastructure.errors.PosException] on errors;
 * the global StatusPages handler converts to application/problem+json.
 */
interface CustomerService {
    /**
     * Creates a new customer with validation and duplicate checking.
     */
    suspend fun createCustomer(request: CustomerDto.CreateCustomerRequestDto): CustomerDto.CustomerResponseDto

    /**
     * Retrieves a customer by their unique identifier.
     */
    suspend fun getCustomerById(customerId: UUID): CustomerDto.CustomerResponseDto

    /**
     * Retrieves all customers with optional filtering and pagination.
     */
    suspend fun getAllCustomers(
        limit: Int = 50,
        offset: Int = 0,
        active: Boolean? = null,
        searchQuery: String? = null,
    ): List<CustomerDto.CustomerResponseDto>

    /**
     * Searches for active customers and returns lightweight summary DTOs.
     */
    suspend fun searchCustomers(
        query: String,
        limit: Int = 10,
    ): List<CustomerDto.CustomerSummaryDto>
}
