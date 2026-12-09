package org.example.project.routes

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.routesrest.combinablePair
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("testdb")
@DisplayName("Combinable Tables Routes")
class CombinableTablesRoutesTest {
    @Nested
    @DisplayName("GET /api/tables/combinable")
    inner class GetAllCombinablePairs {
        @Test
        fun `returns 200 with all pairs`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    val t1 = db.seed.table("T1", 4)
                    val t2 = db.seed.table("T2", 4)
                    val t3 = db.seed.table("T3", 4)
                    db.seed.combinablePair(t1.id, t2.id)
                    db.seed.combinablePair(t2.id, t3.id)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/tables/combinable") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val pairs = testJson.parseToJsonElement(response.bodyAsText()).jsonArray
                assertEquals(2, pairs.size)
            }

        @Test
        fun `returns empty when no pairs configured`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    db.seed.table("T1", 4)
                    db.seed.table("T2", 4)
                    // No combinable pairs created
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/tables/combinable") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val pairs = testJson.parseToJsonElement(response.bodyAsText()).jsonArray
                assertTrue(pairs.isEmpty())
            }

        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, db ->
                val response = client.get("/api/tables/combinable")
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }

    @Nested
    @DisplayName("GET /api/tables/{id}/combinable")
    inner class GetPartnersForTable {
        @Test
        fun `returns partner IDs for table`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    val t1 = db.seed.table("T1", 4)
                    val t2 = db.seed.table("T2", 4)
                    val t3 = db.seed.table("T3", 4)
                    db.seed.combinablePair(t1.id, t2.id)
                    db.seed.combinablePair(t1.id, t3.id)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/tables/1/combinable") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val partners = testJson.parseToJsonElement(response.bodyAsText()).jsonArray
                assertEquals(2, partners.size)
            }

        @Test
        fun `returns empty when no partners`() =
            testDbApp(
                setupData = { db ->
                    db.seed.admin()
                    db.seed.table("T1", 4)
                    db.seed.table("T2", 4)
                    // No pairs for T1
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/tables/1/combinable") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                val partners = testJson.parseToJsonElement(response.bodyAsText()).jsonArray
                assertTrue(partners.isEmpty())
            }

        @Test
        fun `returns 400 for invalid table ID`() =
            testDbApp(
                setupData = { db -> db.seed.admin() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val response =
                    client.get("/api/tables/invalid/combinable") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, db ->
                val response = client.get("/api/tables/1/combinable")
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }

    @Nested
    @DisplayName("PUT /api/tables/{id}/combinable")
    inner class SetCombinablePartners {
        @Test
        fun `returns 200 when manager sets partners`() =
            testDbApp(
                setupData = { db ->
                    db.seed.manager()
                    db.seed.table("T1", 4)
                    db.seed.table("T2", 4)
                    db.seed.table("T3", 4)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsManager(client)
                // Set T2 and T3 as partners of T1
                val requestBody = "[2, 3]"
                val response =
                    client.put("/api/tables/1/combinable") {
                        bearerAuth(token)
                        setBody(TextContent(requestBody, ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.OK, response.status)
            }

        @Test
        fun `returns 403 when cashier attempts`() =
            testDbApp(
                setupData = { db ->
                    db.seed.cashier()
                    db.seed.table("T1", 4)
                    db.seed.table("T2", 4)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsCashier(client)
                val requestBody = "[2]"
                val response =
                    client.put("/api/tables/1/combinable") {
                        bearerAuth(token)
                        setBody(TextContent(requestBody, ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.Forbidden, response.status)
            }

        @Test
        fun `returns error when combining with self`() =
            testDbApp(
                setupData = { db ->
                    db.seed.manager()
                    db.seed.table("T1", 4)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsManager(client)
                // Trying to combine T1 (id=1) with itself
                val requestBody = "[1]"
                val response =
                    client.put("/api/tables/1/combinable") {
                        bearerAuth(token)
                        setBody(TextContent(requestBody, ContentType.Application.Json))
                    }
                assertTrue(response.status.value in 400..499)
            }

        @Test
        fun `returns error when combining with virtual table`() =
            testDbApp(
                setupData = { db ->
                    db.seed.manager()
                    db.seed.table("T1", 4, WellKnownLocationTypes.INDOOR)
                    db.seed.table("VOUCHER", 0, WellKnownLocationTypes.VOUCHER)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsManager(client)
                // Trying to combine T1 (id=1) with VOUCHER table (id=2) — VOUCHER is virtual
                val requestBody = "[2]"
                val response =
                    client.put("/api/tables/1/combinable") {
                        bearerAuth(token)
                        setBody(TextContent(requestBody, ContentType.Application.Json))
                    }
                assertTrue(response.status.value in 400..499)
            }

        @Test
        fun `replaces existing partners on subsequent call`() =
            testDbApp(
                setupData = { db ->
                    db.seed.manager()
                    val t1 = db.seed.table("T1", 4)
                    val t2 = db.seed.table("T2", 4)
                    val t3 = db.seed.table("T3", 4)
                    // Initial pair: T1 <-> T2
                    db.seed.combinablePair(t1.id, t2.id)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsManager(client)

                // Replace T1's partners with only T3
                val requestBody = "[3]"
                val updateResponse =
                    client.put("/api/tables/1/combinable") {
                        bearerAuth(token)
                        setBody(TextContent(requestBody, ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.OK, updateResponse.status)

                // Verify T1 now only has T3 as partner
                val getResponse =
                    client.get("/api/tables/1/combinable") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, getResponse.status)
                val partners = testJson.parseToJsonElement(getResponse.bodyAsText()).jsonArray
                assertEquals(1, partners.size)
                assertEquals(
                    3L,
                    partners
                        .first()
                        .jsonPrimitive.content
                        .toLong(),
                )
            }

        @Test
        fun `can set empty partner list to remove all partners`() =
            testDbApp(
                setupData = { db ->
                    db.seed.manager()
                    val t1 = db.seed.table("T1", 4)
                    val t2 = db.seed.table("T2", 4)
                    db.seed.combinablePair(t1.id, t2.id)
                },
            ) { client, db ->
                val token = TestAuthHelper.loginAsManager(client)

                // Clear T1's partners
                val requestBody = "[]"
                val updateResponse =
                    client.put("/api/tables/1/combinable") {
                        bearerAuth(token)
                        setBody(TextContent(requestBody, ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.OK, updateResponse.status)

                // Verify no partners remain
                val getResponse =
                    client.get("/api/tables/1/combinable") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.OK, getResponse.status)
                val partners = testJson.parseToJsonElement(getResponse.bodyAsText()).jsonArray
                assertTrue(partners.isEmpty())
            }

        @Test
        fun `returns 400 for invalid table ID`() =
            testDbApp(
                setupData = { db -> db.seed.manager() },
            ) { client, db ->
                val token = TestAuthHelper.loginAsManager(client)
                val response =
                    client.put("/api/tables/invalid/combinable") {
                        bearerAuth(token)
                        setBody(TextContent("[1]", ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns 401 without auth`() =
            testDbApp { client, db ->
                val response =
                    client.put("/api/tables/1/combinable") {
                        setBody(TextContent("[2]", ContentType.Application.Json))
                    }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }
}
