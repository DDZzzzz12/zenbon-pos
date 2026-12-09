package org.example.project.routes

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import org.example.project.testutils.seed.routesrest.setApiDocsEnabled
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

@Tag("testdb")
class ApiDocsGateTest {
    private val docPaths =
        listOf(
            "/openapi",
            "/openapi-generated.json",
            "/swagger",
            "/swagger/openapi.json",
        )

    @Test
    fun `docs are 404 when switched off`() =
        testDbApp(setupData = { db -> db.seed.shop() }) { client, db ->
            db.seed.setApiDocsEnabled(false)
            docPaths.forEach { assertEquals(HttpStatusCode.NotFound, client.get(it).status, it) }
            assertEquals(HttpStatusCode.OK, client.get("/health").status)
        }

    @Test
    fun `switching on and off takes effect without a restart`() =
        testDbApp(setupData = { db -> db.seed.shop() }) { client, db ->
            try {
                db.seed.setApiDocsEnabled(true)
                docPaths.forEach { assertEquals(HttpStatusCode.OK, client.get(it).status, it) }
                assertEquals(HttpStatusCode.OK, client.get("/health").status)
                db.seed.setApiDocsEnabled(false)
                docPaths.forEach { assertEquals(HttpStatusCode.NotFound, client.get(it).status, it) }
                assertEquals(HttpStatusCode.OK, client.get("/health").status)
            } finally {
                db.seed.setApiDocsEnabled(false)
            }
        }
}
