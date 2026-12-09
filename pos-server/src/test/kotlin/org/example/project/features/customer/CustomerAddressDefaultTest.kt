package org.example.project.features.customer

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.customer.CustomerAddressDto
import org.example.project.core.domain.dto.customer.CustomerDto
import org.example.project.features.customer.domain.service.CustomerAddressService
import org.example.project.features.customer.domain.service.CustomerService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Review Focus 4: a customer has at most one default address. Creating a default address clears the
 * previous default in the same transaction; a non-default create leaves it alone; an unknown customer
 * writes nothing. Runs the real services.
 */
@Tag("testdb")
class CustomerAddressDefaultTest {
    private fun <T> inKoin(block: suspend (CustomerService, CustomerAddressService) -> T) =
        testDbApp(
            setupData = { db ->
                val koin = GlobalContext.get()
                runBlocking { block(koin.get(), koin.get()) }
            },
        ) { _, db -> }

    private fun address(
        customerId: String,
        street: String,
        isDefault: Boolean,
    ) = CustomerAddressDto.CreateCustomerAddressRequestDto(
        customerId = customerId,
        street = street,
        houseNumber = "1",
        postalCode = "10115",
        city = "Berlin",
        isDefault = isDefault,
    )

    private suspend fun CustomerService.newCustomer(number: String) =
        createCustomer(CustomerDto.CreateCustomerRequestDto(customerNumber = number, firstName = "Anna", lastName = "Schmidt")).id

    @Test
    fun `a second default address leaves exactly one default, the new one`() =
        inKoin { customers, addresses ->
            val customerId = customers.newCustomer("DEF-1")
            addresses.createAddress(address(customerId, "Old", isDefault = true))
            addresses.createAddress(address(customerId, "New", isDefault = true))
            val stored = addresses.getAddressesByCustomerId(UUID.fromString(customerId))
            assertEquals(listOf("Old", "New"), stored.map { it.street })
            assertEquals(listOf("New"), stored.filter { it.isDefault }.map { it.street })
        }

    @Test
    fun `a non-default create keeps the old default`() =
        inKoin { customers, addresses ->
            val customerId = customers.newCustomer("DEF-2")
            addresses.createAddress(address(customerId, "Old", isDefault = true))
            addresses.createAddress(address(customerId, "Other", isDefault = false))
            val stored = addresses.getAddressesByCustomerId(UUID.fromString(customerId))
            assertEquals(listOf("Old"), stored.filter { it.isDefault }.map { it.street })
            assertEquals(2, stored.size)
        }

    @Test
    fun `another customer's default is untouched`() =
        inKoin { customers, addresses ->
            val first = customers.newCustomer("DEF-3")
            val second = customers.newCustomer("DEF-4")
            addresses.createAddress(address(first, "First", isDefault = true))
            addresses.createAddress(address(second, "Second", isDefault = true))
            assertEquals(listOf("First"), addresses.getAddressesByCustomerId(UUID.fromString(first)).filter { it.isDefault }.map { it.street })
        }

    @Test
    fun `an unknown customer is a 404 and writes no row`() =
        inKoin { _, addresses ->
            val failure =
                assertFailsWith<PosException> {
                    addresses.createAddress(address(UUID.randomUUID().toString(), "Nowhere", isDefault = true))
                }
            assertEquals(HttpStatusCode.NotFound, failure.httpStatus)
            assertEquals(0, addresses.getAllAddresses(limit = 50, offset = 0).size)
        }
}
