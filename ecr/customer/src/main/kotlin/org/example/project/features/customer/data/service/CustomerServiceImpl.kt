/**
 * Implementation of CustomerService business logic.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Each operation is one [Transactor] transaction; the create validates the
 * request first and runs its duplicate checks and the insert in the same write transaction.
 */
package org.example.project.features.customer.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.customer.CustomerDto
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.customer.domain.models.NewCustomer
import org.example.project.features.customer.domain.repository.CustomerRepository
import org.example.project.features.customer.domain.service.CustomerService
import org.example.project.features.customer.mapper.toResponse
import org.example.project.features.customer.mapper.toSummary
import org.example.project.infrastructure.errors.PosException
import org.slf4j.LoggerFactory
import java.util.UUID

class CustomerServiceImpl(
    private val customers: CustomerRepository,
    private val tx: Transactor,
) : CustomerService {
    private val logger = LoggerFactory.getLogger(CustomerServiceImpl::class.java)

    override suspend fun createCustomer(request: CustomerDto.CreateCustomerRequestDto): CustomerDto.CustomerResponseDto {
        logger.info("createCustomer: creating customer with number={}", request.customerNumber)
        validate(request)
        return tx.run(write = true) {
            rejectDuplicates(request)
            customers.create(request.toNewCustomer()).toResponse()
        }
    }

    override suspend fun getCustomerById(customerId: UUID): CustomerDto.CustomerResponseDto =
        tx.run {
            customers.findById(customerId)?.toResponse() ?: throw customerNotFound("id=$customerId")
        }

    override suspend fun getAllCustomers(
        limit: Int,
        offset: Int,
        active: Boolean?,
        searchQuery: String?,
    ): List<CustomerDto.CustomerResponseDto> =
        tx.run {
            val result = customers.list(limit, offset, active, searchQuery).map { it.toResponse() }
            logger.debug("getAllCustomers: returned {} customers", result.size)
            result
        }

    override suspend fun searchCustomers(
        query: String,
        limit: Int,
    ): List<CustomerDto.CustomerSummaryDto> =
        tx.run {
            val summaries = customers.list(limit = limit, offset = 0, active = true, search = query).map { it.toSummary() }
            logger.debug("searchCustomers: returned {} results for query={}", summaries.size, query)
            summaries
        }

    private fun validate(request: CustomerDto.CreateCustomerRequestDto) {
        try {
            request.validate()
        } catch (e: IllegalArgumentException) {
            logger.warn("createCustomer: validation failed - {}", e.message)
            throw validationFailed(e.message.orEmpty().ifBlank { "Invalid request" })
        }
    }

    /** The three uniqueness pre-checks, in today's order; the unique indexes stay the last guard. */
    private fun rejectDuplicates(request: CustomerDto.CreateCustomerRequestDto) {
        if (customers.existsByCustomerNumber(request.customerNumber)) {
            logger.warn("createCustomer: customer number already exists")
            throw customerNumberTaken(request.customerNumber)
        }
        request.email?.let {
            if (customers.existsByEmail(it)) {
                logger.warn("createCustomer: email already exists")
                throw emailTaken(it)
            }
        }
        request.phone?.let {
            if (customers.existsByPhone(it)) {
                logger.warn("createCustomer: phone already exists")
                throw phoneTaken(it)
            }
        }
    }

    private fun CustomerDto.CreateCustomerRequestDto.toNewCustomer() =
        NewCustomer(
            customerNumber = customerNumber,
            firstName = firstName,
            lastName = lastName,
            email = email,
            phone = phone,
            notes = notes,
            marketingConsent = marketingConsent,
            dataProcessingConsent = dataProcessingConsent,
        )

    // --- PosException helpers ---

    private fun customerNotFound(detail: String) =
        PosException(
            PosErrorCode.RESOURCE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Customer not found ($detail)",
        )

    private fun customerNumberTaken(num: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.Conflict,
            "Customer number '$num' already taken",
        )

    private fun emailTaken(email: String) =
        PosException(
            PosErrorCode.EMAIL_ALREADY_TAKEN,
            HttpStatusCode.Conflict,
            "Email '$email' already taken",
        )

    private fun phoneTaken(phone: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.Conflict,
            "Phone '$phone' already taken",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
