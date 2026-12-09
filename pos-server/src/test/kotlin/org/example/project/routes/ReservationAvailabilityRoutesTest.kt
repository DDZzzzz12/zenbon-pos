package org.example.project.routes

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.enums.reservation.ReservationStatus
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.platform.openingHours
import org.example.project.testutils.seed.platform.openingHoursOverride
import org.example.project.testutils.seed.routesrest.combinablePair
import org.example.project.testutils.seed.routesrest.deactivateTable
import org.example.project.testutils.seed.routesrest.reservation
import org.example.project.testutils.seed.routesrest.tableAssignment
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("testdb")
@DisplayName("Reservation Availability Routes")
class ReservationAvailabilityRoutesTest {
    @Nested
    @DisplayName("Basic Availability")
    inner class BasicAvailability {
        @Test
        fun `returns 200 with table counts when tables exist and no reservations`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.table("T1", 4)
                    db.seed.table("T2", 4)
                    db.seed.table("T3", 6)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(3, body["totalTables"]?.jsonPrimitive?.content?.toInt())
                assertEquals(3, body["availableTables"]?.jsonPrimitive?.content?.toInt())
                assertEquals(true, body["isOpen"]?.jsonPrimitive?.content?.toBoolean())
            }

        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, db ->
                val response = client.get("/api/reservations/availability?date=2026-03-20")
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }

        @Test
        fun `returns 400 when date parameter missing`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `excludes virtual tables TAKEAWAY from counts`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.table("T1", 4, WellKnownLocationTypes.INDOOR)
                    db.seed.table("TAKEAWAY", 0, WellKnownLocationTypes.TAKEAWAY)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(1, body["totalTables"]?.jsonPrimitive?.content?.toInt())
            }

        @Test
        fun `excludes virtual tables VOUCHER from counts`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.table("T1", 4, WellKnownLocationTypes.INDOOR)
                    db.seed.table("VOUCHER", 0, WellKnownLocationTypes.VOUCHER)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(1, body["totalTables"]?.jsonPrimitive?.content?.toInt())
            }

        @Test
        fun `excludes virtual tables QUICK_SALE from counts`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.table("T1", 4, WellKnownLocationTypes.INDOOR)
                    db.seed.table("QS", 0, WellKnownLocationTypes.QUICK_SALE)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(1, body["totalTables"]?.jsonPrimitive?.content?.toInt())
            }

        @Test
        fun `excludes inactive tables from counts`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.table("T1", 4)
                    db.seed.deactivateTable(db.seed.table("T2", 4).id)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(1, body["totalTables"]?.jsonPrimitive?.content?.toInt())
            }

        @Test
        fun `excludes tables with null seats from counts`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.table("T1", 4)
                    db.seed.table("T2", null)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(1, body["totalTables"]?.jsonPrimitive?.content?.toInt())
            }
    }

    @Nested
    @DisplayName("Opening Hours Integration")
    inner class OpeningHoursIntegration {
        @Test
        fun `returns isOpen=false when restaurant is closed on weekly schedule`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    // Monday = ordinal 0 (dayOfWeek ordinal in this system)
                    db.seed.openingHours(dayOfWeek = 0, isClosed = true)
                    db.seed.table("T1", 4)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                // 2026-03-23 is a Monday
                val response =
                    client.get("/api/reservations/availability?date=2026-03-23") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(false, body["isOpen"]?.jsonPrimitive?.content?.toBoolean())
            }

        @Test
        fun `returns isOpen=false when date has closed override`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.openingHoursOverride(
                        date = LocalDate(2026, 3, 20),
                        isClosed = true,
                        reason = "Public Holiday",
                    )
                    db.seed.table("T1", 4)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(false, body["isOpen"]?.jsonPrimitive?.content?.toBoolean())
            }

        @Test
        fun `returns isOpen=true with openTime and closeTime when hours configured`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    // Friday = dayOfWeek ordinal 4
                    db.seed.openingHours(
                        dayOfWeek = 4,
                        openTime = LocalTime(10, 0),
                        closeTime = LocalTime(22, 0),
                        isClosed = false,
                    )
                    db.seed.table("T1", 4)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                // 2026-03-20 is a Friday
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(true, body["isOpen"]?.jsonPrimitive?.content?.toBoolean())
                assertNotNull(body["openTime"]?.jsonPrimitive?.content)
                assertNotNull(body["closeTime"]?.jsonPrimitive?.content)
            }

        @Test
        fun `returns isOpen=true when no hours configured (always open default)`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    // No opening hours created — should default to open
                    db.seed.table("T1", 4)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(true, body["isOpen"]?.jsonPrimitive?.content?.toBoolean())
            }
    }

    @Nested
    @DisplayName("Occupied Tables")
    inner class OccupiedTables {
        @Test
        fun `tables assigned to overlapping reservations are excluded from available count`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    val admin = db.seed.admin()
                    val t1 = db.seed.table("T1", 4)
                    db.seed.table("T2", 4)
                    db.seed.table("T3", 6)
                    val res =
                        db.seed.reservation(
                            employee = admin,
                            partySize = 3,
                            reservationDate = LocalDate(2026, 3, 20),
                            reservationTime = LocalTime(18, 0),
                            durationMinutes = 120,
                        )
                    db.seed.tableAssignment(res.id, t1.id, 1, admin)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20&time=18:00") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(3, body["totalTables"]?.jsonPrimitive?.content?.toInt())
                assertEquals(2, body["availableTables"]?.jsonPrimitive?.content?.toInt())
            }

        @Test
        fun `tables assigned to non-overlapping reservations are still available`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    val admin = db.seed.admin()
                    val t1 = db.seed.table("T1", 4)
                    db.seed.table("T2", 4)
                    // Reservation from 12:00 to 14:00
                    val res =
                        db.seed.reservation(
                            employee = admin,
                            partySize = 3,
                            reservationDate = LocalDate(2026, 3, 20),
                            reservationTime = LocalTime(12, 0),
                            durationMinutes = 120,
                        )
                    db.seed.tableAssignment(res.id, t1.id, 1, admin)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                // Querying at 18:00, which doesn't overlap with 12:00-14:00
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20&time=18:00") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                // Both tables should be available since earlier reservation doesn't overlap
                assertEquals(2, body["availableTables"]?.jsonPrimitive?.content?.toInt())
            }

        @Test
        fun `cancelled reservations do not block tables`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    val admin = db.seed.admin()
                    val t1 = db.seed.table("T1", 4)
                    val res =
                        db.seed.reservation(
                            employee = admin,
                            partySize = 3,
                            reservationDate = LocalDate(2026, 3, 20),
                            reservationTime = LocalTime(18, 0),
                            durationMinutes = 120,
                            status = ReservationStatus.CANCELLED,
                        )
                    db.seed.tableAssignment(res.id, t1.id, 1, admin)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20&time=18:00") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(1, body["totalTables"]?.jsonPrimitive?.content?.toInt())
                assertEquals(1, body["availableTables"]?.jsonPrimitive?.content?.toInt())
            }

        @Test
        fun `no-show reservations do not block tables`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    val admin = db.seed.admin()
                    val t1 = db.seed.table("T1", 4)
                    val res =
                        db.seed.reservation(
                            employee = admin,
                            partySize = 3,
                            reservationDate = LocalDate(2026, 3, 20),
                            reservationTime = LocalTime(18, 0),
                            durationMinutes = 120,
                            status = ReservationStatus.NO_SHOW,
                        )
                    db.seed.tableAssignment(res.id, t1.id, 1, admin)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20&time=18:00") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(1, body["availableTables"]?.jsonPrimitive?.content?.toInt())
            }

        @Test
        fun `completed reservations do not block tables`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    val admin = db.seed.admin()
                    val t1 = db.seed.table("T1", 4)
                    val res =
                        db.seed.reservation(
                            employee = admin,
                            partySize = 3,
                            reservationDate = LocalDate(2026, 3, 20),
                            reservationTime = LocalTime(18, 0),
                            durationMinutes = 120,
                            status = ReservationStatus.COMPLETED,
                        )
                    db.seed.tableAssignment(res.id, t1.id, 1, admin)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20&time=18:00") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(1, body["availableTables"]?.jsonPrimitive?.content?.toInt())
            }

        @Test
        fun `tables with active walk-in sessions on today are excluded`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    // createTableWithSession creates a table with an active session
                    db.seed.tableWithSession("T1")
                    db.seed.table("T2", 4)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                // Use today's date so the walk-in session exclusion logic applies
                val today =
                    java.time.LocalDate
                        .now()
                        .toString()
                val response =
                    client.get("/api/reservations/availability?date=$today") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                // T1 has active session so should be excluded; T2 is free
                assertEquals(2, body["totalTables"]?.jsonPrimitive?.content?.toInt())
                assertEquals(1, body["availableTables"]?.jsonPrimitive?.content?.toInt())
            }
    }

    @Nested
    @DisplayName("Party Size Accommodation")
    inner class PartySizeAccommodation {
        @Test
        fun `canAccommodate=true when single table fits party`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.table("T1", 6)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20&partySize=4") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(true, body["canAccommodate"]?.jsonPrimitive?.content?.toBoolean())
            }

        @Test
        fun `canAccommodate=false when no table has enough seats`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.table("T1", 2)
                    db.seed.table("T2", 2)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20&partySize=8") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(false, body["canAccommodate"]?.jsonPrimitive?.content?.toBoolean())
            }

        @Test
        fun `canAccommodate=null when partySize not provided`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.table("T1", 4)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                // When partySize is not provided, canAccommodate should be absent or null
                val canAccommodate = body["canAccommodate"]
                assertTrue(canAccommodate == null || canAccommodate.toString() == "null")
            }

        @Test
        fun `canAccommodate=true when combinable tables can seat party`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    val t1 = db.seed.table("T1", 3)
                    val t2 = db.seed.table("T2", 3)
                    // Create combinable pair — combined they seat 6
                    db.seed.combinablePair(t1.id, t2.id)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20&partySize=5") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(true, body["canAccommodate"]?.jsonPrimitive?.content?.toBoolean())
            }
    }

    @Nested
    @DisplayName("Available Table Details")
    inner class AvailableTableDetails {
        @Test
        fun `response includes availableTableDetails with correct fields`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    db.seed.admin()
                    db.seed.table("T1", 4, WellKnownLocationTypes.INDOOR)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                val details = body["availableTableDetails"]?.jsonArray
                assertNotNull(details)
                assertTrue(details.isNotEmpty())
                val table = details.first().jsonObject
                assertNotNull(table["tableId"])
                assertNotNull(table["tableNumber"])
                assertNotNull(table["seats"])
                assertNotNull(table["locationType"])
                assertNotNull(table["combinableWith"])
            }

        @Test
        fun `combinableWith lists only IDs from available tables`() =
            testDbApp(
                setupData = { db ->
                    db.seed.shop()
                    val admin = db.seed.admin()
                    val t1 = db.seed.table("T1", 4)
                    val t2 = db.seed.table("T2", 4)
                    val t3 = db.seed.table("T3", 4)
                    // T1 is combinable with T2 and T3
                    db.seed.combinablePair(t1.id, t2.id)
                    db.seed.combinablePair(t1.id, t3.id)
                    // Make T3 occupied by a reservation at 18:00
                    val res =
                        db.seed.reservation(
                            employee = admin,
                            partySize = 2,
                            reservationDate = LocalDate(2026, 3, 20),
                            reservationTime = LocalTime(18, 0),
                            durationMinutes = 120,
                        )
                    db.seed.tableAssignment(res.id, t3.id, 1, admin)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/reservations/availability?date=2026-03-20&time=18:00") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = testJson.parseToJsonElement(response.bodyAsText()).jsonObject
                val details = body["availableTableDetails"]?.jsonArray ?: return@testDbApp
                // Find T1 in the details
                val t1Detail = details.map { it.jsonObject }.find { it["tableNumber"]?.jsonPrimitive?.content == "T1" }
                assertNotNull(t1Detail)
                val combinableWith = t1Detail["combinableWith"]?.jsonArray ?: return@testDbApp
                // T3 is occupied so should NOT be listed in combinableWith for T1
                val combinableIds = combinableWith.map { it.jsonPrimitive.content }
                assertTrue(
                    combinableIds.none { id ->
                        // t3 ID should not appear
                        details.none { it.jsonObject["tableId"]?.jsonPrimitive?.content == id }
                    },
                )
            }
    }
}
