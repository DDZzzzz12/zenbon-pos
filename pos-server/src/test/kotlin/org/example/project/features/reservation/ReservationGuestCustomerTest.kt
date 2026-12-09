package org.example.project.features.reservation

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.customer.CustomerDto
import org.example.project.core.domain.dto.reservation.ReservationDto
import org.example.project.features.customer.domain.service.CustomerService
import org.example.project.features.reservation.domain.service.ReservationService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Review Focus 3: a reservation guest becomes a customer exactly once. A known phone reuses that customer; an
 * unknown phone creates one `RES-…` customer with the guest's name split into first and last name; a guest the
 * customer rules reject refuses the reservation and leaves neither a customer nor a reservation row behind.
 * Runs the real services.
 */
@Tag("testdb")
class ReservationGuestCustomerTest {
    private class Services(
        val reservations: ReservationService,
        val customers: CustomerService,
        val employeeId: String,
    ) {
        suspend fun customerCount() = customers.getAllCustomers(limit = 1000).size

        suspend fun reservationCount() = reservations.getByDate(DATE, null, null, 0).size

        suspend fun reserve(
            guestName: String,
            guestPhone: String?,
            employee: String = employeeId,
        ) = reservations.create(
            employee,
            ReservationDto.CreateRequestDto(
                guestName = guestName,
                guestPhone = guestPhone,
                partySize = 2,
                reservationDate = DATE,
                reservationTime = "19:00",
            ),
        )
    }

    private fun inKoin(block: suspend Services.() -> Unit) =
        testDbApp(
            setupData = { db ->
                db.seed.shop()
                val admin = db.seed.admin()
                val koin = GlobalContext.get()
                runBlocking { Services(koin.get(), koin.get(), admin.id.toString()).block() }
            },
        ) { _, db -> }

    @Test
    fun `a known phone reuses that customer`() =
        inKoin {
            val known =
                customers.createCustomer(
                    CustomerDto.CreateCustomerRequestDto(customerNumber = "K-1", firstName = "Anna", lastName = "Schmidt", phone = "0170111"),
                )
            val reservation = reserve("Someone Else", "0170111")
            assertEquals(known.id, reservation.customerId)
            assertEquals("Anna Schmidt", reservation.customerName)
            assertEquals(1, customerCount())
        }

    @Test
    fun `an unknown phone creates one customer with the name split at the first space`() =
        inKoin {
            val reservation = reserve("  Anna Maria   Schmidt ", "0170222")
            val created = customers.getAllCustomers(limit = 1000).single()
            assertEquals(created.id, reservation.customerId)
            assertTrue(created.customerNumber.startsWith("RES-"), created.customerNumber)
            assertEquals("Anna", created.firstName)
            assertEquals("Maria Schmidt", created.lastName)
            assertEquals("0170222", created.phone)
            assertEquals("Anna Maria Schmidt", reservation.customerName)
        }

    @Test
    fun `a single name becomes both first and last name`() =
        inKoin {
            reserve("Cher", "0170333")
            val created = customers.getAllCustomers(limit = 1000).single()
            assertEquals("Cher", created.firstName)
            assertEquals("Cher", created.lastName)
        }

    @Test
    fun `no phone links no customer and creates none`() =
        inKoin {
            val reservation = reserve("Walk In", null)
            assertEquals(null, reservation.customerId)
            assertEquals(0, customerCount())
        }

    @Test
    fun `a phone longer than the DTO allows is refused and writes no row`() =
        inKoin {
            val failure = assertFailsWith<PosException> { reserve("Anna Schmidt", "0".repeat(21)) }
            assertEquals(HttpStatusCode.BadRequest, failure.httpStatus)
            assertEquals("Phone number must not exceed 20 characters", failure.message)
            assertEquals(0, customerCount())
            assertEquals(0, reservationCount())
        }

    @Test
    fun `a guest name the customer rules reject refuses the reservation and writes no row`() =
        inKoin {
            // 60 characters: within the reservation's 100, beyond the customer's KUNDE_NAME 50
            val failure = assertFailsWith<IllegalArgumentException> { reserve("Anna " + "S".repeat(55), "0170444") }
            assertTrue(failure.message.orEmpty().startsWith("Customer name (KUNDE_NAME) must not exceed 50 characters"), failure.message)
            assertEquals(0, customerCount())
            assertEquals(0, reservationCount())
        }

    @Test
    fun `a reservation insert that fails after the guest customer was created leaves no customer behind`() =
        inKoin {
            // An employee id with no row: the customer insert succeeds, the reservation insert then fails.
            assertFails { reserve("Anna Schmidt", "0170555", employee = UUID.randomUUID().toString()) }
            assertEquals(0, customerCount())
            assertEquals(0, reservationCount())
        }

    private companion object {
        const val DATE = "2026-03-20"
    }
}
