package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.domain.enums.scheduler.ScheduledJobType
import org.example.project.core.domain.enums.scheduler.TriggerSource
import org.example.project.features.scheduler.domain.repository.JobExecutionRepository
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.routesrest.scheduledJob
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals

/**
 * HTTP contract of `GET /api/scheduled-jobs/{id}`, `POST /api/scheduled-jobs/{id}/run` and
 * `GET /api/scheduled-jobs/{id}/executions`. The only job that is run is ENTRY_LOG_RETENTION, which prunes the
 * entry log of the test database.
 */
@Tag("testdb")
class ScheduledJobDetailRoutesTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `GET job returns its configuration and recent executions`() {
        lateinit var jobId: String
        testDbApp(setupData = { db ->
            db.seed.manager()
            jobId =
                db.seed
                    .scheduledJob(ScheduledJobType.ENTRY_LOG_RETENTION)
                    .id
                    .toString()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)

            val res = client.get("/api/scheduled-jobs/$jobId") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
            val job = obj(res.bodyAsText()).getValue("job").jsonObject
            assertEquals(jobId, job.getValue("id").jsonPrimitive.content)
            assertEquals("ENTRY_LOG_RETENTION", job.getValue("type").jsonPrimitive.content)
            assertEquals("DAILY", job.getValue("frequency").jsonPrimitive.content)
            assertEquals("03:00", job.getValue("timeOfDay").jsonPrimitive.content)
            assertEquals(0, obj(res.bodyAsText()).getValue("recentExecutions").jsonArray.size)
        }
    }

    @Test
    fun `GET job answers 404 for an unknown id and 400 for a malformed one`() =
        testDbApp(setupData = { it.seed.manager() }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/scheduled-jobs/${UUID.randomUUID()}") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/scheduled-jobs/not-a-uuid") { bearerAuth(token) }.status)
        }

    @Test
    fun `POST run executes the job now, records a MANUAL execution and lists it in the history`() {
        lateinit var jobId: String
        testDbApp(setupData = { db ->
            db.seed.manager()
            jobId =
                db.seed
                    .scheduledJob(ScheduledJobType.ENTRY_LOG_RETENTION, enabled = false)
                    .id
                    .toString()
        }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)

            val run = client.post("/api/scheduled-jobs/$jobId/run") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, run.status, run.bodyAsText())
            val execution = obj(run.bodyAsText())
            assertEquals(jobId, execution.getValue("jobId").jsonPrimitive.content)
            assertEquals("MANUAL", execution.getValue("triggerSource").jsonPrimitive.content)
            assertEquals("SUCCESS", execution.getValue("status").jsonPrimitive.content, run.bodyAsText())

            val history = client.get("/api/scheduled-jobs/$jobId/executions") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, history.status, history.bodyAsText())
            val page = obj(history.bodyAsText())
            assertEquals(1, page.getValue("total").jsonPrimitive.int)
            assertEquals(50, page.getValue("limit").jsonPrimitive.int)
            assertEquals(0, page.getValue("offset").jsonPrimitive.int)
            assertEquals(
                execution.getValue("id").jsonPrimitive.content,
                page
                    .getValue("items")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("id")
                    .jsonPrimitive.content,
            )
        }
    }

    @Test
    fun `POST run answers 404 for an unknown job and 400 for a malformed id`() =
        testDbApp(setupData = { it.seed.manager() }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)
            assertEquals(HttpStatusCode.NotFound, client.post("/api/scheduled-jobs/${UUID.randomUUID()}/run") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.post("/api/scheduled-jobs/nope/run") { bearerAuth(token) }.status)
        }

    /** The route documents `409 The job is already running`; the manual run must not start a second copy. */
    @Test
    fun `POST run answers 409 while the job is already running`() {
        lateinit var jobId: String
        testDbApp(setupData = { db ->
            db.seed.manager()
            val job = db.seed.scheduledJob(ScheduledJobType.ENTRY_LOG_RETENTION)
            jobId = job.id.toString()
            db.seed.write { db.seed.repository<JobExecutionRepository>().insertRunning(job.id, TriggerSource.SCHEDULED, Instant.now()) }
        }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)
            val res = client.post("/api/scheduled-jobs/$jobId/run") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Conflict, res.status, res.bodyAsText())
        }
    }

    @Test
    fun `executions page with limit and offset, an unknown job is 404 and a malformed id is 400`() {
        lateinit var jobId: String
        testDbApp(setupData = { db ->
            db.seed.manager()
            val job = db.seed.scheduledJob(ScheduledJobType.ENTRY_LOG_RETENTION)
            jobId = job.id.toString()
            repeat(3) { n ->
                db.seed.write {
                    db.seed.repository<JobExecutionRepository>().insertSkipped(
                        job.id,
                        TriggerSource.SCHEDULED,
                        Instant.now().minusSeconds(n * 60L),
                        "test",
                    )
                }
            }
        }) { client, _ ->
            val token = TestAuthHelper.loginAsManager(client)

            val page = obj(client.get("/api/scheduled-jobs/$jobId/executions?limit=2&offset=2") { bearerAuth(token) }.bodyAsText())
            assertEquals(3, page.getValue("total").jsonPrimitive.int)
            assertEquals(1, page.getValue("items").jsonArray.size)
            assertEquals(2, page.getValue("limit").jsonPrimitive.int)
            assertEquals(2, page.getValue("offset").jsonPrimitive.int)

            val unknown = client.get("/api/scheduled-jobs/${UUID.randomUUID()}/executions") { bearerAuth(token) }
            assertEquals(HttpStatusCode.NotFound, unknown.status, "an unknown job must be 404, not an empty history: ${unknown.bodyAsText()}")
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/scheduled-jobs/nope/executions") { bearerAuth(token) }.status)
        }
    }

    @Test
    fun `the three endpoints need the manager capability`() {
        lateinit var jobId: String
        testDbApp(setupData = { db ->
            db.seed.cashier()
            jobId =
                db.seed
                    .scheduledJob()
                    .id
                    .toString()
        }) { client, _ ->
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/scheduled-jobs/$jobId").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/scheduled-jobs/$jobId/run").status)
            val cashier = TestAuthHelper.loginAsCashier(client)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/scheduled-jobs/$jobId") { bearerAuth(cashier) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.post("/api/scheduled-jobs/$jobId/run") { bearerAuth(cashier) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/scheduled-jobs/$jobId/executions") { bearerAuth(cashier) }.status)
        }
    }
}
