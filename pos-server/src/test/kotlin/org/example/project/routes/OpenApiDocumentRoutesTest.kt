package org.example.project.routes

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.testutils.seed.routesrest.setApiDocsEnabled
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What `GET /openapi` serves once the API documentation is switched on (the 404 gate is in `ApiDocsGateTest`). */
@Tag("testdb")
class OpenApiDocumentRoutesTest {
    @Test
    fun `serves a JSON OpenAPI document generated from the routing tree, documenting the KDoc'd operations`() =
        testDbApp(setupData = { it.seed.shop() }) { client, db ->
            try {
                db.seed.setApiDocsEnabled(true)

                val res = client.get("/openapi")

                assertEquals(HttpStatusCode.OK, res.status)
                assertEquals(ContentType.Application.Json, res.contentType()?.withoutParameters())
                val doc = Json.parseToJsonElement(res.bodyAsText()).jsonObject
                assertTrue(
                    doc
                        .getValue("openapi")
                        .jsonPrimitive.content
                        .startsWith("3."),
                    "an OpenAPI 3 document",
                )
                assertTrue(
                    doc
                        .getValue("info")
                        .jsonObject
                        .getValue("title")
                        .jsonPrimitive.content
                        .isNotBlank(),
                )
                val paths = doc.getValue("paths").jsonObject
                listOf("/api/bank-accounts/{id}", "/api/scheduled-jobs/{id}/run", "/api/statistics/financial", "/api/update/check").forEach {
                    assertTrue(paths.containsKey(it), "the document must describe $it")
                }
                assertTrue(paths.getValue("/api/bank-accounts/{id}").jsonObject.containsKey("get"))
            } finally {
                db.seed.setApiDocsEnabled(false)
            }
        }
}
