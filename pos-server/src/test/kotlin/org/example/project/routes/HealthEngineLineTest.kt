package org.example.project.routes

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.database.DatabaseFactory
import org.example.project.db.EngineKind
import org.example.project.infrastructure.plugins.HealthText
import org.example.project.testutils.SqliteTestDbHandle
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testApp
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `/health` names the SQLite engine (step 4 T6) and leaves the PostgreSQL body exactly as it was: the pool-stats line
 * with the optional drift line, and no `Database engine` line.
 */
@Tag("testdb")
class HealthEngineLineTest {
    private val postgresBody =
        Regex(
            """OK - Database connected\. Pool stats: \{activeConnections=\d+, idleConnections=\d+, totalConnections=\d+, """ +
                """threadsAwaitingConnection=\d+, maximumPoolSize=\d+, poolName=[^}]*\}(\nSchema drift: (\d+|unknown))?""",
        )

    @Test
    fun postgresBodyUnchanged() =
        testDbApp { client, _ ->
            val response = client.get("/health")
            assertEquals(HttpStatusCode.OK, response.status)
            val body = response.bodyAsText()
            assertTrue(postgresBody.matches(body), body)
            assertFalse(body.contains("Database engine"))
        }

    @Test
    fun postgresTextIsByteIdentical() {
        val stats = mapOf<String, Any>("activeConnections" to 1, "poolName" to "p")
        assertEquals(
            "OK - Database connected. Pool stats: {activeConnections=1, poolName=p}\nSchema drift: 0",
            HealthText.connected(EngineKind.POSTGRES, { stats }, { "Schema drift: 0" }),
        )
        assertEquals(
            "OK - Database connected. Pool stats: {activeConnections=1, poolName=p}",
            HealthText.connected(EngineKind.POSTGRES, { stats }, { null }),
        )
    }

    @Test
    fun sqliteBodyHasEngineLine() {
        val handle = SqliteTestDbHandle.open()
        try {
            testApp(engine = { handle.engine }) { client ->
                val response = client.get("/health")
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals(
                    "OK - Database connected (SQLite). Pool stats: n/a\nDatabase engine: SQLite (test/demo only)",
                    response.bodyAsText(),
                )
            }
        } finally {
            handle.close()
        }
    }

    @Test
    fun notInitializedBodyUnchanged() =
        testDbApp { client, _ ->
            DatabaseFactory.close()
            val response = client.get("/health")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("OK - Application running (database not initialized)", response.bodyAsText())
        }
}
