package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.routesrest.changelogRelease
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("testdb")
class ChangelogRoutesTest {
    @Test
    fun `GET changelog returns 200 with the 1_0_10 backfill row when authenticated`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                db.seed.defaultVatRates()
                db.changelogRelease()
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val res = client.get("/api/v1/changelog?page=0&size=20") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, res.status, "body: ${res.bodyAsText()}")
            assertTrue(res.bodyAsText().contains("\"releaseVersion\":\"1.0.10\""), "backfill row missing")
            assertTrue(res.bodyAsText().contains("\"highlightsEn\""))
        }

    @Test
    fun `GET changelog without bearer returns 401`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                db.seed.defaultVatRates()
            },
        ) { client, db ->
            val res = client.get("/api/v1/changelog")
            assertEquals(HttpStatusCode.Unauthorized, res.status)
        }

    @Test
    fun `GET changelog with size over 100 returns 400`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                db.seed.defaultVatRates()
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val res = client.get("/api/v1/changelog?size=999") { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, res.status)
        }

    @Test
    fun `GET changelog with negative page returns 400`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                db.seed.defaultVatRates()
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val res = client.get("/api/v1/changelog?page=-1") { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, res.status)
        }
}
