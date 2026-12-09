package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * HTTP contract of `/api/tse/queue`: status, listing and its filters, a single entry, the manual retry (refused while no TSE answers) and cancel
 * (with the mandatory reason), the retry-service controls, and the cleanup of old entries - success and refusal
 * for each, plus the capability split.
 *
 * Entries are inserted as rows: a PENDING or FAILED entry is exactly what a TSE outage leaves behind. No test drives
 * a real TSE device; the retry of a signable entry therefore only reaches the "device cannot sign" answer.
 */
@Tag("testdb")
class TseSigningQueueRoutesHttpTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun TestDbScope.entry(
        reference: String,
        status: String,
        createdAt: String = "2026-11-01T10:00:00",
        entityType: String = "BILL",
        retryCount: Int = 0,
        lastError: String? = null,
    ): Long =
        seed.rows.insert(
            "tse_signing_queue",
            "reference_id" to reference,
            "entity_type" to entityType,
            "process_type" to "Kassenbeleg-V1",
            "process_data" to "Beleg^10.60_0.00_0.00_0.00_0.00^10.60:Bar",
            "client_id" to "TERM-Q1",
            "signing_status" to status,
            "retry_count" to retryCount,
            "max_retries" to 10,
            "last_error" to lastError,
            "created_at" to LocalDateTime.parse(createdAt),
            "priority" to 5,
        )

    private suspend fun HttpClient.postJson(
        path: String,
        token: String,
        body: String,
    ): HttpResponse =
        post(path) {
            bearerAuth(token)
            setBody(TextContent(body, ContentType.Application.Json))
        }

    private fun idsOf(text: String): List<Long> =
        Json.parseToJsonElement(text).jsonArray.map {
            it.jsonObject
                .getValue("id")
                .jsonPrimitive.long
        }

    private fun statusOf(
        db: TestDbScope,
        id: Long,
    ): String = db.sql.strings("SELECT signing_status FROM tse_signing_queue WHERE id = ?", id).single()!!

    @Test
    fun `status counts the entries by state and names the oldest waiting one`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, db ->
            db.entry("1", "PENDING", createdAt = "2026-11-02T09:00:00")
            db.entry("2", "PENDING", createdAt = "2026-11-01T08:30:00")
            db.entry("3", "QUEUED", createdAt = "2026-11-03T09:00:00")
            db.entry("4", "FAILED", retryCount = 10, lastError = "TSE down")
            db.entry("5", "SIGNED")
            db.entry("6", "CANCELLED")
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/tse/queue/status") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals(6L, body.getValue("totalEntries").jsonPrimitive.long)
            assertEquals(2L, body.getValue("pendingCount").jsonPrimitive.long)
            assertEquals(0L, body.getValue("processingCount").jsonPrimitive.long)
            assertEquals(1L, body.getValue("queuedCount").jsonPrimitive.long)
            assertEquals(1L, body.getValue("signedCount").jsonPrimitive.long)
            assertEquals(1L, body.getValue("failedCount").jsonPrimitive.long)
            assertEquals(1L, body.getValue("cancelledCount").jsonPrimitive.long)
            assertEquals(
                10.0,
                body
                    .getValue("averageRetryCount")
                    .jsonPrimitive.content
                    .toDouble(),
            )
            assertTrue(
                body
                    .getValue("oldestPendingAge")
                    .jsonPrimitive.content
                    .startsWith("2026-11-01T08:30"),
                "the oldest waiting entry is named by its creation time: $body",
            )
        }

    @Test
    fun `an empty queue reports zero everywhere and no oldest entry`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val body = obj(client.get("/api/tse/queue/status") { bearerAuth(token) }.bodyAsText())
            assertEquals(0L, body.getValue("totalEntries").jsonPrimitive.long)
            assertEquals(0L, body.getValue("pendingCount").jsonPrimitive.long)
            assertEquals(
                0.0,
                body
                    .getValue("averageRetryCount")
                    .jsonPrimitive.content
                    .toDouble(),
            )
            assertEquals("null", body.getValue("oldestPendingAge").toString())
        }

    @Test
    fun `entries lists PENDING by default and filters by status and entity type with paging`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, db ->
            val p1 = db.entry("10", "PENDING", createdAt = "2026-11-01T10:00:00")
            val p2 = db.entry("11", "PENDING", createdAt = "2026-11-01T11:00:00")
            val failed = db.entry("12", "FAILED", lastError = "boom")
            val kb = db.entry("13", "QUEUED", entityType = "KASSENBUCH")
            val token = TestAuthHelper.loginAsAdmin(client)

            val default = client.get("/api/tse/queue/entries") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, default.status, default.bodyAsText())
            assertEquals(setOf(p1, p2), idsOf(default.bodyAsText()).toSet(), "no filter lists the PENDING entries")

            val onlyFailed = client.get("/api/tse/queue/entries?status=FAILED") { bearerAuth(token) }
            val failedRows = Json.parseToJsonElement(onlyFailed.bodyAsText()).jsonArray
            assertEquals(1, failedRows.size)
            assertEquals(
                failed,
                failedRows[0]
                    .jsonObject
                    .getValue("id")
                    .jsonPrimitive.long,
            )
            assertEquals(
                "boom",
                failedRows[0]
                    .jsonObject
                    .getValue("lastError")
                    .jsonPrimitive.content,
            )
            assertEquals(
                "FAILED",
                failedRows[0]
                    .jsonObject
                    .getValue("signingStatus")
                    .jsonPrimitive.content,
            )

            val byType = client.get("/api/tse/queue/entries?entityType=KASSENBUCH") { bearerAuth(token) }
            assertEquals(listOf(kb), idsOf(byType.bodyAsText()))

            val page = client.get("/api/tse/queue/entries?status=PENDING&limit=1&offset=1") { bearerAuth(token) }
            assertEquals(1, Json.parseToJsonElement(page.bodyAsText()).jsonArray.size)
        }

    @Test
    fun `entries refuses an unknown status or entity type and out-of-range paging with 400`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            for (query in listOf("status=DONE", "entityType=INVOICE", "limit=0", "limit=1001", "offset=-1")) {
                val res = client.get("/api/tse/queue/entries?$query") { bearerAuth(token) }
                assertEquals(HttpStatusCode.BadRequest, res.status, "$query -> ${res.bodyAsText()}")
                assertEquals("VALIDATION_FAILED", obj(res.bodyAsText()).getValue("code").jsonPrimitive.content, query)
            }
        }

    @Test
    fun `one entry is returned with its full record, and an unknown or malformed id is refused`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, db ->
            val id = db.entry("77", "FAILED", retryCount = 3, lastError = "TSE_CONNECTION_FAILED")
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.get("/api/tse/queue/entries/$id") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals(id, body.getValue("id").jsonPrimitive.long)
            assertEquals("77", body.getValue("referenceId").jsonPrimitive.content)
            assertEquals("BILL", body.getValue("entityType").jsonPrimitive.content)
            assertEquals("Kassenbeleg-V1", body.getValue("processType").jsonPrimitive.content)
            assertEquals("TERM-Q1", body.getValue("clientId").jsonPrimitive.content)
            assertEquals("FAILED", body.getValue("signingStatus").jsonPrimitive.content)
            assertEquals(3, body.getValue("retryCount").jsonPrimitive.int)
            assertEquals(10, body.getValue("maxRetries").jsonPrimitive.int)
            assertEquals("TSE_CONNECTION_FAILED", body.getValue("lastError").jsonPrimitive.content)
            assertEquals(5, body.getValue("priority").jsonPrimitive.int)

            assertEquals(HttpStatusCode.NotFound, client.get("/api/tse/queue/entries/999999") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/tse/queue/entries/abc") { bearerAuth(token) }.status)
        }

    @Test
    fun `retry refuses a malformed id, an unknown id, and entries that are already signed or cancelled`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, db ->
            val signed = db.entry("20", "SIGNED")
            val cancelled = db.entry("21", "CANCELLED")
            val token = TestAuthHelper.loginAsAdmin(client)

            assertEquals(HttpStatusCode.BadRequest, client.post("/api/tse/queue/entries/abc/retry") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.NotFound, client.post("/api/tse/queue/entries/999999/retry") { bearerAuth(token) }.status)
            for (id in listOf(signed, cancelled)) {
                val res = client.post("/api/tse/queue/entries/$id/retry") { bearerAuth(token) }
                assertEquals(HttpStatusCode.Conflict, res.status, res.bodyAsText())
                assertEquals("TSE_OPERATION_REJECTED", obj(res.bodyAsText()).getValue("code").jsonPrimitive.content)
            }
            assertEquals("SIGNED", statusOf(db, signed), "a refused retry changes nothing")
            assertEquals("CANCELLED", statusOf(db, cancelled), "a refused retry changes nothing")
        }

    /**
     * rt77: with no TSE answering, a retry used to answer 200 and quietly re-queue the entry. It now refuses with 503
     * TSE_UNREACHABLE before anything is written, so the entry keeps its status, count and error.
     */
    @Test
    fun `retry without a reachable TSE is refused with 503 and changes nothing`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, db ->
            val id = db.entry("22", "FAILED", retryCount = 10, lastError = "TSE_CONNECTION_FAILED")
            val token = TestAuthHelper.loginAsAdmin(client)

            val res = client.post("/api/tse/queue/entries/$id/retry") { bearerAuth(token) }

            assertEquals(HttpStatusCode.ServiceUnavailable, res.status, res.bodyAsText())
            assertEquals("TSE_UNREACHABLE", obj(res.bodyAsText()).getValue("code").jsonPrimitive.content)
            assertEquals("FAILED", statusOf(db, id), "a refused retry changes nothing")
            assertEquals(
                listOf("10"),
                db.sql.strings("SELECT retry_count FROM tse_signing_queue WHERE id = ?", id),
                "the attempt count is untouched",
            )
        }

    @Test
    fun `cancel abandons an entry with a reason, records it, and refuses a missing reason or unknown id`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, db ->
            val id = db.entry("30", "FAILED", retryCount = 10, lastError = "TSE_CONNECTION_FAILED")
            val token = TestAuthHelper.loginAsAdmin(client)

            assertEquals(HttpStatusCode.BadRequest, client.post("/api/tse/queue/entries/abc/cancel") { bearerAuth(token) }.status)
            val noBody = client.post("/api/tse/queue/entries/$id/cancel") { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, noBody.status, noBody.bodyAsText())
            val blank = client.postJson("/api/tse/queue/entries/$id/cancel", token, """{"reason":"   "}""")
            assertEquals(HttpStatusCode.BadRequest, blank.status, blank.bodyAsText())
            assertEquals("FAILED", statusOf(db, id), "a refused cancel changes nothing")
            assertEquals(HttpStatusCode.NotFound, client.postJson("/api/tse/queue/entries/999999/cancel", token, """{"reason":"x"}""").status)

            val ok = client.postJson("/api/tse/queue/entries/$id/cancel", token, """{"reason":"Geraet ersetzt"}""")
            assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())
            val body = obj(ok.bodyAsText())
            assertEquals(id, body.getValue("id").jsonPrimitive.long)
            assertEquals("CANCELLED", body.getValue("signingStatus").jsonPrimitive.content)
            assertEquals("CANCELLED", statusOf(db, id))
            assertEquals(
                listOf("TSE_QUEUE_CANCELLED"),
                db.sql.strings("SELECT operation FROM transaction_audit_log WHERE operation = 'TSE_QUEUE_CANCELLED'"),
                "the abandonment is audited",
            )
        }

    @Test
    fun `pause and resume flip the retry service and trigger runs a cycle`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val paused = client.post("/api/tse/queue/pause") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, paused.status, paused.bodyAsText())
            val pausedBody = obj(paused.bodyAsText())
            assertTrue(pausedBody.getValue("success").jsonPrimitive.boolean)
            assertEquals("Retry service paused", pausedBody.getValue("message").jsonPrimitive.content)

            val resumed = client.post("/api/tse/queue/resume") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, resumed.status, resumed.bodyAsText())
            val resumedBody = obj(resumed.bodyAsText())
            assertTrue(resumedBody.getValue("success").jsonPrimitive.boolean)
            assertEquals("Retry service resumed", resumedBody.getValue("message").jsonPrimitive.content)

            val trigger = client.post("/api/tse/queue/trigger") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, trigger.status, trigger.bodyAsText())
            val triggerBody = obj(trigger.bodyAsText())
            assertEquals(0, triggerBody.getValue("processedCount").jsonPrimitive.int, "an empty queue processes nothing")
            assertEquals(0, triggerBody.getValue("failureCount").jsonPrimitive.int)
        }

    @Test
    fun `cleanup deletes only old settled entries, keeps waiting ones, and refuses a day count outside 1 to 365`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, db ->
            val oldSigned = db.entry("40", "SIGNED", createdAt = "2020-01-01T10:00:00")
            val oldCancelled = db.entry("41", "CANCELLED", createdAt = "2020-01-01T10:00:00")
            val oldPending = db.entry("42", "PENDING", createdAt = "2020-01-01T10:00:00")
            // rt77: a FAILED entry never got its signature; the cleanup keeps it until it is retried or abandoned.
            val oldFailed = db.entry("45", "FAILED", createdAt = "2020-01-01T10:00:00")
            val oldQueued = db.entry("43", "QUEUED", createdAt = "2020-01-01T10:00:00")
            val freshSigned = db.entry("44", "SIGNED", createdAt = "2999-01-01T10:00:00")
            val token = TestAuthHelper.loginAsAdmin(client)

            for (days in listOf(0, 366)) {
                val res = client.postJson("/api/tse/queue/cleanup", token, """{"olderThanDays":$days}""")
                assertEquals(HttpStatusCode.BadRequest, res.status, "$days -> ${res.bodyAsText()}")
            }
            assertEquals(6, db.sql.strings("SELECT id FROM tse_signing_queue").size, "a refused cleanup deletes nothing")

            val res = client.postJson("/api/tse/queue/cleanup", token, """{"olderThanDays":30}""")
            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val body = obj(res.bodyAsText())
            assertEquals(2, body.getValue("deletedCount").jsonPrimitive.int)
            assertEquals(30, body.getValue("olderThanDays").jsonPrimitive.int)
            val left =
                db.sql
                    .strings("SELECT id FROM tse_signing_queue ORDER BY id")
                    .map { it!!.toLong() }
                    .toSet()
            assertEquals(setOf(oldPending, oldQueued, oldFailed, freshSigned), left)
            assertTrue(oldSigned !in left && oldCancelled !in left)

            val defaulted = client.postJson("/api/tse/queue/cleanup", token, "not json")
            assertEquals(HttpStatusCode.OK, defaulted.status, "an unparseable body falls back to the default")
            assertEquals(30, obj(defaulted.bodyAsText()).getValue("olderThanDays").jsonPrimitive.int)
        }

    @Test
    fun `the queue is admin only - a manager and a cashier get 403, no token 401`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            db.seed.manager()
            db.seed.cashier()
        }) { client, db ->
            val id = db.entry("50", "PENDING")
            val calls: List<Pair<String, String>> =
                listOf(
                    "GET" to "/api/tse/queue/status",
                    "GET" to "/api/tse/queue/entries",
                    "GET" to "/api/tse/queue/entries/$id",
                    "POST" to "/api/tse/queue/entries/$id/retry",
                    "POST" to "/api/tse/queue/entries/$id/cancel",
                    "POST" to "/api/tse/queue/pause",
                    "POST" to "/api/tse/queue/resume",
                    "POST" to "/api/tse/queue/trigger",
                    "POST" to "/api/tse/queue/cleanup",
                )
            for (token in listOf(TestAuthHelper.loginAsManager(client), TestAuthHelper.loginAsCashier(client))) {
                for ((method, path) in calls) {
                    val res = if (method == "GET") client.get(path) { bearerAuth(token) } else client.postJson(path, token, """{"reason":"x"}""")
                    assertEquals(HttpStatusCode.Forbidden, res.status, "$method $path")
                }
            }
            for ((method, path) in calls) {
                val res = if (method == "GET") client.get(path) else client.post(path)
                assertEquals(HttpStatusCode.Unauthorized, res.status, "$method $path")
            }
            assertEquals("PENDING", statusOf(db, id), "refused calls changed nothing")
        }
}
