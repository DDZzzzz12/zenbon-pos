package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import org.example.project.core.domain.enums.setup.StartPageTarget
import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.features.startpage.WebEntryRegistry
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.setBrowserStationRoles
import org.example.project.testutils.seed.routes.clearWebAccessSettings
import org.example.project.testutils.seed.routesrest.setApiDocsEnabled
import org.example.project.testutils.seed.routesrest.setStartPageDefault
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * `GET /`, `HEAD /` and `POST /start-page`. The web-access and browser-station settings live in the
 * process-wide ShopConfigurationManager cache, so every test resets them before and after.
 */
@Tag("testdb")
class StartPageRoutesTest {
    /**
     * An initialised server (InitialSetupServiceImpl: admin user + shop info + at least one setting).
     * The setting is written by [reset], which every initialised test runs before its first request.
     */
    private fun seed(db: TestDbScope) {
        db.seed.admin()
        db.seed.shop()
    }

    private fun reset(db: TestDbScope) {
        db.seed.clearWebAccessSettings()
        db.seed.setBrowserStationRoles(emptySet())
    }

    /** Runs [block] on a seeded, reset server and resets the shared settings afterwards. */
    private fun seededApp(block: suspend ApplicationTestBuilder.(HttpClient, TestDbScope) -> Unit) =
        testDbApp(setupData = { db -> seed(db) }) { client, db ->
            reset(db)
            try {
                block(client, db)
            } finally {
                reset(db)
            }
        }

    private fun ApplicationTestBuilder.noRedirectClient(cookies: Boolean = false): HttpClient =
        createClient {
            followRedirects = false
            expectSuccess = false
            if (cookies) install(HttpCookies)
        }

    @Test
    fun `the seeded server reports itself initialised`() =
        seededApp { client, db ->
            assertTrue("\"isInitialized\":true" in client.get("/api/setup/status").bodyAsText().replace(" ", ""))
        }

    @Test
    fun `shows the page with admin and manual, no pos, no api docs`() =
        seededApp { client, db ->
            val response = client.get("/") { header(HttpHeaders.AcceptLanguage, "de") }
            assertEquals(HttpStatusCode.OK, response.status)
            val html = response.bodyAsText()
            assertTrue("href=\"/admin/\"" in html)
            assertTrue("href=\"/manual/\"" in html)
            assertFalse("href=\"/pos/\"" in html)
            assertFalse("href=\"/swagger\"" in html)
            assertTrue("Test Shop" in html)
            assertTrue(response.headers[HttpHeaders.ContentType].orEmpty().startsWith("text/html"))
            assertEquals("no-cache", response.headers[HttpHeaders.CacheControl])
            assertTrue(response.headers["Content-Security-Policy"]!!.startsWith("default-src 'none'"))
            assertEquals("nosniff", response.headers["X-Content-Type-Options"])
        }

    @Test
    fun `pos and api docs appear when enabled, without a restart`() =
        seededApp { client, db ->
            db.seed.setBrowserStationRoles(setOf(TerminalRole.CASHIER))
            db.seed.setApiDocsEnabled(true)
            val html = client.get("/").bodyAsText()
            assertTrue("href=\"/pos/\"" in html)
            assertTrue("href=\"/swagger\"" in html)
            reset(db)
            val after = client.get("/").bodyAsText()
            assertFalse("href=\"/pos/\"" in after)
            assertFalse("href=\"/swagger\"" in after)
        }

    @Test
    fun `chinese when asked`() =
        seededApp { client, db ->
            val html = client.get("/") { header(HttpHeaders.AcceptLanguage, "zh-CN,zh;q=0.9") }.bodyAsText()
            assertTrue("网页管理后台" in html)
        }

    @Test
    fun `setting a browser default redirects there, start shows the page, reset clears it`() =
        seededApp { _, db ->
            val c = noRedirectClient(cookies = true)
            val set = c.submitForm("/start-page", parameters { append("target", "admin") })
            assertEquals(HttpStatusCode.SeeOther, set.status)
            assertEquals("/admin/", set.headers[HttpHeaders.Location])
            val setCookies = set.headers.getAll(HttpHeaders.SetCookie).orEmpty()
            val cookie = setCookies.single { it.startsWith("pos_start=") }
            assertTrue("HttpOnly" in cookie, cookie)
            assertTrue("SameSite=Lax" in cookie, cookie)
            assertFalse("\$x-enc" in cookie, "no stray encoding attribute: $cookie")

            val root = c.get("/")
            assertEquals(HttpStatusCode.Found, root.status)
            assertEquals("/admin/", root.headers[HttpHeaders.Location])
            assertEquals(HttpStatusCode.OK, c.get("/?start").status)

            val cleared = c.submitForm("/start-page", parameters { append("target", "none") })
            assertEquals(HttpStatusCode.SeeOther, cleared.status)
            assertEquals("/?start", cleared.headers[HttpHeaders.Location])
            assertEquals(HttpStatusCode.OK, c.get("/").status)
        }

    @Test
    fun `server default applies, browser cookie overrides it`() =
        seededApp { _, db ->
            db.seed.setBrowserStationRoles(setOf(TerminalRole.CASHIER))
            db.seed.setStartPageDefault(StartPageTarget.POS)
            val c = noRedirectClient(cookies = true)
            assertEquals("/pos/", c.get("/").headers[HttpHeaders.Location])
            c.submitForm("/start-page", parameters { append("target", "admin") })
            assertEquals("/admin/", c.get("/").headers[HttpHeaders.Location])
        }

    @Test
    fun `an unavailable server default shows the page with its label`() =
        seededApp { client, db ->
            db.seed.setStartPageDefault(StartPageTarget.POS)
            val response = client.get("/") { header(HttpHeaders.AcceptLanguage, "en") }
            assertEquals(HttpStatusCode.OK, response.status)
            val html = response.bodyAsText()
            assertTrue("Server default: Browser till / order station" in html, html)
        }

    @Test
    fun `forged target and forged cookie never redirect off the registry`() =
        seededApp { _, db ->
            val c = noRedirectClient()
            val forged = c.submitForm("/start-page", parameters { append("target", "https://evil.example") })
            assertEquals(HttpStatusCode.BadRequest, forged.status)
            assertTrue(forged.headers.getAll(HttpHeaders.SetCookie).isNullOrEmpty(), "a refused target sets no cookie")
            val r = c.get("/") { header(HttpHeaders.Cookie, "pos_start=https%3A%2F%2Fevil.example") }
            assertEquals(HttpStatusCode.OK, r.status)
            val setCookies = r.headers.getAll(HttpHeaders.SetCookie).orEmpty()
            assertTrue(setCookies.any { it.startsWith("pos_start=") && "Max-Age=0" in it }, setCookies.toString())
        }

    @Test
    fun `pos as a browser default is refused with BROWSER_STATIONS_OFF while stations are off`() =
        seededApp { _, db ->
            val c = noRedirectClient()
            val off = c.submitForm("/start-page", parameters { append("target", "pos") })
            assertEquals(HttpStatusCode.BadRequest, off.status)
            assertTrue("BROWSER_STATIONS_OFF" in off.bodyAsText())
            assertTrue(off.headers.getAll(HttpHeaders.SetCookie).isNullOrEmpty(), "a refused target sets no cookie")

            db.seed.setBrowserStationRoles(setOf(TerminalRole.CASHIER))
            val on = c.submitForm("/start-page", parameters { append("target", "pos") })
            assertEquals(HttpStatusCode.SeeOther, on.status)
            assertEquals("/pos/", on.headers[HttpHeaders.Location])
        }

    @Test
    fun `a post without a form body is a 400, never a 500`() =
        seededApp { _, _ ->
            val c = noRedirectClient()
            val none = c.post("/start-page")
            assertEquals(HttpStatusCode.BadRequest, none.status, "no content type, no body")
            val wrong =
                listOf(
                    ContentType.Application.Json to "{\"target\":\"admin\"}",
                    ContentType.Text.Plain to "target=admin",
                )
            wrong.forEach { (type, body) ->
                val r =
                    c.post("/start-page") {
                        contentType(type)
                        setBody(body)
                    }
                assertEquals(HttpStatusCode.BadRequest, r.status, "content type $type")
                assertTrue(r.headers.getAll(HttpHeaders.SetCookie).isNullOrEmpty(), "a refused post sets no cookie")
            }
        }

    @Test
    fun `an uninitialised server sends everyone to the admin`() =
        testDbApp { _, db ->
            try {
                reset(db)
                val c = noRedirectClient()
                assertEquals("/admin/", c.get("/").headers[HttpHeaders.Location])
                assertEquals("/admin/", c.get("/?start").headers[HttpHeaders.Location])
            } finally {
                reset(db)
            }
        }

    @Test
    fun `HEAD answers like GET without a body`() =
        seededApp { client, db ->
            val r = client.head("/")
            assertEquals(HttpStatusCode.OK, r.status)
            assertEquals("no-cache", r.headers[HttpHeaders.CacheControl])
            assertEquals("", r.bodyAsText())
        }

    @Test
    fun `HEAD forwards like GET`() =
        seededApp { _, db ->
            db.seed.setStartPageDefault(StartPageTarget.ADMIN)
            val r = noRedirectClient().head("/")
            assertEquals(HttpStatusCode.Found, r.status)
            assertEquals("/admin/", r.headers[HttpHeaders.Location])
        }

    @Test
    fun `every registry path is routed`() =
        seededApp { client, db ->
            db.seed.setBrowserStationRoles(setOf(TerminalRole.CASHIER))
            db.seed.setApiDocsEnabled(true)
            WebEntryRegistry.all.forEach { entry ->
                assertNotEquals(HttpStatusCode.NotFound, client.get(entry.path).status, entry.path)
            }
        }
}
