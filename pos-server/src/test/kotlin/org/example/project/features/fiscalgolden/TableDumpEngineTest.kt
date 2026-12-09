package org.example.project.features.fiscalgolden

import org.example.project.db.EngineKind
import org.example.project.testutils.SqliteTestDbHandle
import org.example.project.testutils.TestDatabase
import org.example.project.testutils.TestDb
import org.example.project.testutils.seed.DumpSpelling
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.TestSql
import org.example.project.testutils.seed.asDbBoolean
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The row-dump spelling the fiscal goldens rely on, with literal expected text on both engines. */
@Tag("testdb")
class TableDumpEngineTest {
    private val expected =
        "name|is_active|updated_at\n" +
            "A|TRUE|2026-03-02 22:00:00\n" +
            "B|FALSE|2026-03-02 22:00:00.5\n" +
            "C|TRUE|2026-03-02 22:00:00.000123\n"

    @Test
    fun `postgres dumps booleans and timestamps in the golden spelling`() = dumpOn(TestDb.newDatabase())

    @Test
    fun `sqlite dumps booleans and timestamps in the same golden spelling`() = dumpOn(SqliteTestDbHandle.open())

    private fun dumpOn(db: TestDatabase) {
        db.use {
            val rows = TestSeed(db.engine).rows

            fun insert(
                name: String,
                active: Boolean,
                at: kotlinx.datetime.LocalDateTime,
            ) = rows.insert("payment_type", "name" to name, "is_active" to active, "updated_at" to at)
            insert("A", true, kotlinx.datetime.LocalDateTime(2026, 3, 2, 22, 0, 0))
            insert("B", false, kotlinx.datetime.LocalDateTime(2026, 3, 2, 22, 0, 0, 500_000_000))
            insert("C", true, kotlinx.datetime.LocalDateTime(2026, 3, 2, 22, 0, 0, 123_000))
            val sql = TestSql(db.dataSource)
            assertEquals(expected, TableDump.dump(sql, "payment_type", listOf("name", "is_active", "updated_at"), "name"))
            assertEquals(true, sql.rows("SELECT is_active FROM payment_type WHERE name = 'A'").single()["is_active"].asDbBoolean())
            assertEquals(false, sql.rows("SELECT is_active FROM payment_type WHERE name = 'B'").single()["is_active"].asDbBoolean())
        }
    }

    @Test
    fun `the spelling converts SQLite text by the Postgres column type and leaves Postgres values alone`() {
        assertEquals("TRUE", DumpSpelling.spell(EngineKind.SQLITE, "payment_type", "is_active", "1"))
        assertEquals("FALSE", DumpSpelling.spell(EngineKind.SQLITE, "payment_type", "is_active", "0"))
        assertEquals("2026-03-02 22:00:00", DumpSpelling.spell(EngineKind.SQLITE, "payment_type", "updated_at", "2026-03-02T22:00:00.000000"))
        assertEquals("2026-03-02 22:00:00.5", DumpSpelling.spell(EngineKind.SQLITE, "payment_type", "updated_at", "2026-03-02T22:00:00.500000"))
        assertEquals("2026-03-02 22:00:00.000123", DumpSpelling.spell(EngineKind.SQLITE, "payment_type", "updated_at", "2026-03-02T22:00:00.000123"))
        assertEquals("Bar", DumpSpelling.spell(EngineKind.SQLITE, "payment_type", "name", "Bar"))
        assertEquals(null, DumpSpelling.spell(EngineKind.SQLITE, "payment_type", "updated_at", null))
        assertEquals("1", DumpSpelling.spell(EngineKind.POSTGRES, "payment_type", "is_active", "1"))
        assertEquals("2026-03-02T22:00:00.000000", DumpSpelling.spell(EngineKind.POSTGRES, "payment_type", "updated_at", "2026-03-02T22:00:00.000000"))
        assertFailsWith<IllegalStateException> { DumpSpelling.spell(EngineKind.SQLITE, "payment_type", "is_active", "x") }
    }
}
