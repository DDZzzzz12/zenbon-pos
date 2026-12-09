package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The server's ContentNegotiation Json is the ONE encoder every API response goes through.
 * Pretty-printing it inflates every payload by 15-30% for no consumer: all four client Json
 * instances (PosHttpClient plus the three HttpClientFactory actuals) are compact.
 */
@Tag("testdb")
@DisplayName("API responses are serialized compactly")
class JsonPayloadCompactnessTest {
    @Test
    fun `product list response contains no pretty-print whitespace`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                val cat = db.seed.category("Compact Cat")
                db.seed.createProduct(
                    categoryId = cat.id,
                    productName = "Compact A",
                    productNumber = "CMP_A",
                )
                db.seed.createProduct(
                    categoryId = cat.id,
                    productName = "Compact B",
                    productNumber = "CMP_B",
                )
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.get("/api/products") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status)

            val body = response.bodyAsText()
            assertTrue(
                body.contains("CMP_A") && body.contains("CMP_B"),
                "sanity: both seeded products must be in the body; got:\n$body",
            )
            assertFalse(
                body.contains('\n'),
                "a pretty-printed body puts every field on its own line; the server Json must set " +
                    "prettyPrint = false. Body was:\n$body",
            )
            assertFalse(
                body.contains("\": "),
                "compact JSON writes \"key\":value with no space after the colon; got:\n$body",
            )
        }
}
