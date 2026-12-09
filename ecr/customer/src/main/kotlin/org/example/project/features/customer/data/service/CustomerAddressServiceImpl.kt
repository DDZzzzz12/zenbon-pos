/**
 * Implementation of CustomerAddressService business logic.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Each operation is one [Transactor] transaction. The create parses and validates
 * its request before opening one; inside it checks the customer, clears the old default when the new
 * address is the default, and inserts, so a customer never ends with two default addresses.
 */
package org.example.project.features.customer.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.customer.CustomerAddressDto
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.customer.domain.models.NewCustomerAddress
import org.example.project.features.customer.domain.repository.CustomerAddressRepository
import org.example.project.features.customer.domain.repository.CustomerRepository
import org.example.project.features.customer.domain.service.CustomerAddressService
import org.example.project.features.customer.mapper.toResponse
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.toDecimal
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.util.UUID

class CustomerAddressServiceImpl(
    private val addresses: CustomerAddressRepository,
    private val customers: CustomerRepository,
    private val tx: Transactor,
) : CustomerAddressService {
    private val logger = LoggerFactory.getLogger(CustomerAddressServiceImpl::class.java)

    override suspend fun createAddress(request: CustomerAddressDto.CreateCustomerAddressRequestDto): CustomerAddressDto.CustomerAddressResponseDto {
        logger.info("createAddress: creating address for customerId={}", request.customerId)
        val new = parse(request)
        return tx.run(write = true) {
            customers.findById(new.customerId) ?: run {
                logger.warn("createAddress: customer not found customerId={}", request.customerId)
                throw customerNotFound(request.customerId)
            }
            if (new.isDefault) addresses.clearDefaults(new.customerId)
            addresses.create(new).toResponse()
        }
    }

    override suspend fun getAddressesByCustomerId(
        customerId: UUID,
        addressType: String?,
    ): List<CustomerAddressDto.CustomerAddressResponseDto> =
        tx.run {
            customers.findById(customerId) ?: throw customerNotFound(customerId.toString())
            addresses.listByCustomer(customerId, addressType).map { it.toResponse() }
        }

    override suspend fun getAllAddresses(
        limit: Int,
        offset: Int,
    ): List<CustomerAddressDto.CustomerAddressResponseDto> = tx.run { addresses.listAll(limit, offset).map { it.toResponse() } }

    /** Validates and parses the request; any [IllegalArgumentException] (a bad UUID or number too) is a 400. */
    private fun parse(request: CustomerAddressDto.CreateCustomerAddressRequestDto): NewCustomerAddress =
        try {
            request.validate()
            NewCustomerAddress(
                customerId = UUID.fromString(request.customerId),
                addressType = request.addressType,
                isDefault = request.isDefault,
                street = request.street,
                houseNumber = request.houseNumber,
                apartment = request.apartment,
                postalCode = request.postalCode,
                city = request.city,
                state = request.state,
                country = request.country,
                additionalInfo = request.additionalInfo,
                latitude = request.latitude?.let { BigDecimal(it).toDecimal() },
                longitude = request.longitude?.let { BigDecimal(it).toDecimal() },
            )
        } catch (e: IllegalArgumentException) {
            logger.warn("createAddress: validation failed - {}", e.message)
            throw validationFailed(e.message ?: "Validation failed")
        }

    // --- PosException helpers ---

    private fun customerNotFound(customerId: String) =
        PosException(
            PosErrorCode.RESOURCE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Customer with id=$customerId not found",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
