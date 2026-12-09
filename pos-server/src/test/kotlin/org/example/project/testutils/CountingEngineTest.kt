package org.example.project.testutils

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import org.example.project.db.DatabaseEngine
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

/**
 * Proves the harness the query-count assertions (`BillSummaryBatchLoadTest`, `BillRelationLinksTest`) rely on really
 * observes the SQL an engine runs. Without this, an N+1 regression test could pass because the counter silently saw
 * nothing. Step 5 S4r: this replaces `QueryCounterTest`, which proved the same of the Exposed statement interceptor
 * `QueryCounter` (deleted with it; a repository over TestDb runs on the engine's driver, which `QueryCounter` never saw).
 */
@Tag("testdb")
@DisplayName("countingEngine observes the SQL the engine's driver executes")
class CountingEngineTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun tearDown() = db.close()

    private fun DatabaseEngine.locationTypes(): Long =
        driver
            .executeQuery(
                null,
                "SELECT count(*) FROM location_types",
                { cursor: SqlCursor ->
                    cursor.next()
                    QueryResult.Value(cursor.getLong(0)!!)
                },
                0,
            ).value

    @Test
    fun `counts one per executed query, returns the real result and ignores the uncounted engine`() {
        val count = AtomicInteger()
        val counting = countingEngine(db.engine, count)

        assertEquals(0, count.get(), "nothing runs before the first query")
        assertEquals(5L, counting.locationTypes(), "the counting driver must return what the real one returns")
        assertEquals(1, count.get(), "one query is observed as exactly one")
        counting.locationTypes()
        counting.locationTypes()
        assertEquals(3, count.get(), "three queries are observed as three")

        db.engine.locationTypes()
        assertEquals(3, count.get(), "a query on the uncounted engine must not be observed")
    }

    @Test
    fun `an engine nobody queried counts nothing and two counters do not mix`() {
        val first = AtomicInteger()
        val second = AtomicInteger()
        val a = countingEngine(db.engine, first)
        val b = countingEngine(db.engine, second)

        a.locationTypes()
        assertEquals(1, first.get())
        assertEquals(0, second.get(), "recording an unrelated engine must capture nothing")
        b.locationTypes()
        b.locationTypes()
        assertEquals(1, first.get())
        assertEquals(2, second.get())
    }
}
