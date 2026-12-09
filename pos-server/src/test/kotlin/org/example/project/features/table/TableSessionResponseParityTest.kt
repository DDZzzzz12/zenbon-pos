package org.example.project.features.table

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.domain.dto.customer.CustomerAddressDto
import org.example.project.core.domain.dto.customer.CustomerDto
import org.example.project.core.domain.dto.table.TableSessionDto
import org.example.project.features.customer.domain.models.CustomerAddressFormat
import org.example.project.features.customer.domain.models.NewCustomer
import org.example.project.features.customer.domain.models.NewCustomerAddress
import org.example.project.features.customer.domain.repository.CustomerAddressRepository
import org.example.project.features.customer.domain.repository.CustomerRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.table.mapper.TableSessionResponses
import org.example.project.money.Decimal
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.services.asLocalDateTime
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The record-built session responses ([TableSessionResponses]) equal what the entity `TableSession.toResponse()`
 * answered, for a delivery session with customer and address, a plain dine-in session and a completed training
 * session. The session-customer endpoint prints the address coordinates at the column's scale 8 (`0.00000000` for a
 * stored zero; the entity mapper printed `0E-8`).
 *
 * On TestDb (step 5 S4c) the reference side reads the columns the entity mapper read with plain SQL and builds the DTO
 * as it did (the summaries' full name and short address through the same `fullName` rule and `CustomerAddressFormat`);
 * the entity itself is no longer available.
 */
@Tag("testdb")
class TableSessionResponseParityTest {
    /** Session ids of the three fixtures. */
    private data class Fixture(
        val delivery: Long,
        val dineIn: Long,
        val training: Long,
    )

    private fun TestDbScope.seedSessions(): Fixture {
        val delivery = seed.tableWithSession("PAR_DEL")
        val dineIn = seed.tableWithSession("PAR_DIN")
        val training = seed.tableWithSession("PAR_TRN", training = true)
        seed.write {
            val customer =
                seed.repository<CustomerRepository>().create(
                    NewCustomer("PAR-1", "Ada", "Lovelace", "ada@example.com", "0301", null, false, true),
                )
            val address =
                seed.repository<CustomerAddressRepository>().create(
                    NewCustomerAddress(
                        customerId = customer.id,
                        addressType = "delivery",
                        isDefault = true,
                        street = "Hauptstr.",
                        houseNumber = "12a",
                        apartment = "3. OG",
                        postalCode = "10115",
                        city = "Berlin",
                        state = null,
                        country = "Germany",
                        additionalInfo = null,
                        latitude = Decimal.parse("0"),
                        longitude = Decimal.parse("13.405"),
                    ),
                )
            val sessions = seed.repository<TableSessionRepository>()
            check(sessions.assignCustomer(delivery.sessionId, customer.id, delivery = true, deliveryPhoneNumber = "0302"))
            check(sessions.setDeliveryAddress(delivery.sessionId, address.id))
        }
        seed.completeSession(training.sessionId)
        return Fixture(delivery.sessionId, dineIn.sessionId, training.sessionId)
    }

    private fun Any?.toDateTime() = asLocalDateTime()

    /** What `TableSession.toResponse()` built, from the columns it read. */
    private fun TestDbScope.legacyResponse(id: Long): TableSessionDto.TableSessionResponseDto {
        val row =
            sql
                .rows(
                    "SELECT s.table_session_id, t.table_number, s.employee_id, e.employee_number, s.start_time, s.end_time, s.completed, " +
                        "s.delivery, s.is_training, s.customer_id, s.delivery_address_id FROM table_session s " +
                        "JOIN r_table t ON t.table_id = s.table_id JOIN employees e ON e.employee_id = s.employee_id " +
                        "WHERE s.table_session_id = ?",
                    id,
                ).single()
        val customer =
            row["customer_id"]?.let { customerId ->
                sql
                    .rows(
                        "SELECT customer_id, customer_number, first_name, last_name, email, phone, is_active FROM customers WHERE customer_id = ?",
                        customerId,
                    ).single()
                    .let {
                        CustomerDto.CustomerSummaryDto(
                            id = it["customer_id"].toString(),
                            customerNumber = it["customer_number"] as String,
                            fullName = "${it["first_name"]} ${it["last_name"]}",
                            email = it["email"] as String?,
                            phone = it["phone"] as String?,
                            isActive = it.bool("is_active"),
                        )
                    }
            }
        val address =
            row["delivery_address_id"]?.let { addressId ->
                sql
                    .rows(
                        "SELECT address_id, address_type, is_default, street, house_number, city, country FROM customer_addresses WHERE address_id = ?",
                        addressId,
                    ).single()
                    .let {
                        CustomerAddressDto.CustomerAddressSummaryDto(
                            id = it["address_id"].toString(),
                            addressType = it["address_type"] as String,
                            isDefault = it.bool("is_default"),
                            shortAddress = CustomerAddressFormat.short(it["street"] as String, it["house_number"] as String, it["city"] as String),
                            city = it["city"] as String,
                            country = it["country"] as String,
                        )
                    }
            }
        return TableSessionDto.TableSessionResponseDto(
            id = row.long("table_session_id"),
            tableNumber = row["table_number"] as String,
            employeeId = row["employee_id"].toString(),
            employeeNumber = row["employee_number"] as String,
            isDelivery = row.bool("delivery"),
            customer = customer,
            deliveryAddress = address,
            startTime = row["start_time"].toDateTime(),
            endTime = row["end_time"].toDateTime(),
            completed = row.bool("completed"),
            isTraining = row.bool("is_training"),
        )
    }

    @Test
    fun `record responses equal the entity responses field by field`() =
        testDbApp { _, db ->
            val ids = db.seedSessions().let { listOf(it.delivery, it.dineIn, it.training) }

            val fromEntities = ids.map { db.legacyResponse(it) }
            val fromRecords =
                runBlocking {
                    db.engine.transactor.run {
                        val sessions = db.seed.repository<TableSessionRepository>()
                        GlobalContext.get().get<TableSessionResponses>().toResponses(ids.map { assertNotNull(sessions.findById(it)) })
                    }
                }

            assertEquals(fromEntities.size, fromRecords.size)
            fromEntities.zip(fromRecords).forEach { (entity, record) ->
                assertEquals(entity.id, record.id)
                assertEquals(entity.tableNumber, record.tableNumber)
                assertEquals(entity.employeeId, record.employeeId)
                assertEquals(entity.employeeNumber, record.employeeNumber)
                assertEquals(entity.isDelivery, record.isDelivery)
                assertEquals(entity.customer, record.customer)
                assertEquals(entity.deliveryAddress, record.deliveryAddress)
                assertEquals(entity.startTime, record.startTime)
                assertEquals(entity.endTime, record.endTime)
                assertEquals(entity.completed, record.completed)
                assertEquals(entity.isTraining, record.isTraining)
                assertEquals(entity, record)
            }
            assertNotNull(fromRecords[0].customer, "the delivery fixture carries its customer")
            assertNotNull(fromRecords[0].deliveryAddress, "the delivery fixture carries its address")
        }

    @Test
    fun `the session customer endpoint prints a zero latitude at scale 8`() =
        testDbApp(setupData = { it.seed.admin() }) { client, db ->
            val delivery = db.seedSessions().delivery
            val token = TestAuthHelper.loginAsAdmin(client)

            val response = client.get("/api/tables/sessions/$delivery/customer") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
            val address = assertNotNull(body["deliveryAddress"]).jsonObject
            assertEquals("0.00000000", address["latitude"]?.jsonPrimitive?.content)
            assertEquals("13.40500000", address["longitude"]?.jsonPrimitive?.content)
            assertEquals(
                "Ada Lovelace",
                body["customer"]
                    ?.jsonObject
                    ?.get("fullName")
                    ?.jsonPrimitive
                    ?.content,
            )
        }
}
