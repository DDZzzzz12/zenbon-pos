package org.example.project.db.testing

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SchemaParityTest {
    private val pgBase =
        "CREATE TABLE c(id SERIAL PRIMARY KEY, name VARCHAR(100) NOT NULL UNIQUE, " +
            "v VARCHAR(50) NOT NULL DEFAULT 'EVERYWHERE', p NUMERIC(8,5) NOT NULL)"

    private fun sqliteBase(
        nameNotNull: Boolean = true,
        default: String = "EVERYWHERE",
        pType: String = "TEXT",
    ) = "CREATE TABLE c(id INTEGER PRIMARY KEY, name TEXT ${if (nameNotNull) "NOT NULL " else ""}UNIQUE, " +
        "v TEXT NOT NULL DEFAULT '$default', p $pType NOT NULL)"

    private val families = mapOf("c.p" to "decimal")

    private fun run(
        sqlite: String,
        pgDdl: String = pgBase,
    ): Pair<List<TableShape>, List<TableShape>> {
        val pg = EmbeddedPostgresServer.newDatabase()
        pg.connection.use { conn -> pgDdl.split(";").filter { it.isNotBlank() }.forEach { conn.createStatement().execute(it) } }
        SqliteTestFile().use { file ->
            JdbcSqliteDriver("jdbc:sqlite:${file.path}").use { driver ->
                sqlite.split(";").filter { it.isNotBlank() }.forEach { driver.execute(null, it, 0) }
                return SchemaSnapshot.ofSqlite(driver) to SchemaSnapshot.ofPostgres(pg)
            }
        }
    }

    private fun failure(
        sqlite: String,
        pgDdl: String = pgBase,
        fams: Map<String, String> = families,
        stubs: Set<String> = emptySet(),
    ): String {
        val (s, p) = run(sqlite, pgDdl)
        return assertFailsWith<AssertionError> { SchemaParity.assertMatches(s, p, fams, stubs) }.message!!
    }

    @Test
    fun `matching schemas pass`() {
        val (s, p) = run(sqliteBase())
        SchemaParity.assertMatches(s, p, families)
    }

    @Test
    fun `default drift names column and both defaults`() {
        val m = failure(sqliteBase(default = "ALL"))
        assertContains(m, "c.v")
        assertContains(m, "ALL")
        assertContains(m, "EVERYWHERE")
    }

    @Test
    fun `nullability drift names column`() {
        assertContains(failure(sqliteBase(nameNotNull = false)), "c.name")
    }

    @Test
    fun `family mismatch names column`() {
        // c.p declared TEXT in sqlite with no decimal mapping: text vs numeric
        assertContains(failure(sqliteBase(), fams = emptyMap()), "c.p")
    }

    @Test
    fun `table missing in postgres names table`() {
        val m = failure(sqliteBase() + ";CREATE TABLE d(id INTEGER PRIMARY KEY)")
        assertContains(m, "table d")
    }

    @Test
    fun `sqlite column missing in postgres names column`() {
        val m = failure(sqliteBase().replace("p TEXT NOT NULL", "p TEXT NOT NULL, extra TEXT"))
        assertContains(m, "c.extra")
    }

    @Test
    fun `extra postgres column fails on non-stub and passes on stub`() {
        val pg = pgBase.replace("p NUMERIC(8,5) NOT NULL", "p NUMERIC(8,5) NOT NULL, more TEXT")
        assertContains(failure(sqliteBase(), pgDdl = pg), "c.more")
        val (s, p) = run(sqliteBase(), pg)
        SchemaParity.assertMatches(s, p, families, stubTables = setOf("c"))
    }

    @Test
    fun `unique set drift names table`() {
        val pg = pgBase.replace("NOT NULL UNIQUE,", "NOT NULL,")
        assertContains(failure(sqliteBase(), pgDdl = pg), "table c: unique sets differ")
    }

    @Test
    fun `stub table tolerates extra postgres unique sets but not missing ones`() {
        val pg = pgBase.replace("p NUMERIC(8,5) NOT NULL", "p NUMERIC(8,5) NOT NULL, code TEXT UNIQUE")
        val (s, p) = run(sqliteBase(), pg)
        SchemaParity.assertMatches(s, p, families, stubTables = setOf("c"))
        assertContains(failure(sqliteBase(), pgDdl = pg), "table c: unique sets differ")
        val noName = pg.replace("NOT NULL UNIQUE,", "NOT NULL,")
        assertContains(failure(sqliteBase(), pgDdl = noName, stubs = setOf("c")), "table c: unique sets differ")
    }

    @Test
    fun `boolean default 1 matches TRUE and 0 does not`() {
        val pg = "CREATE TABLE b(id SERIAL PRIMARY KEY, is_active BOOLEAN NOT NULL DEFAULT TRUE)"
        val fams = mapOf("b.is_active" to "boolean")

        fun sq(d: Int) = "CREATE TABLE b(id INTEGER PRIMARY KEY, is_active INTEGER NOT NULL DEFAULT $d)"
        val (s, p) = run(sq(1), pg)
        SchemaParity.assertMatches(s, p, fams)
        assertContains(failure(sq(0), pg, fams), "b.is_active")
    }

    @Test
    fun `decimal defaults compare numerically`() {
        val pg = "CREATE TABLE d(id SERIAL PRIMARY KEY, amt NUMERIC(8,2) NOT NULL DEFAULT 0.00)"
        val sq = "CREATE TABLE d(id INTEGER PRIMARY KEY, amt TEXT NOT NULL DEFAULT '0')"
        val (s, p) = run(sq, pg)
        SchemaParity.assertMatches(s, p, mapOf("d.amt" to "decimal"))
    }

    @Test
    fun `REAL on SQLite and real on Postgres match as float`() {
        val pg = "CREATE TABLE f(id SERIAL PRIMARY KEY, x REAL, y REAL NOT NULL)"
        val sq = "CREATE TABLE f(id INTEGER PRIMARY KEY, x REAL, y REAL NOT NULL)"
        val (s, p) = run(sq, pg)
        SchemaParity.assertMatches(s, p, emptyMap())
    }

    @Test
    fun `double precision on Postgres is float`() {
        val pg = "CREATE TABLE f(id SERIAL PRIMARY KEY, x DOUBLE PRECISION NOT NULL)"
        val sq = "CREATE TABLE f(id INTEGER PRIMARY KEY, x REAL NOT NULL)"
        val (s, p) = run(sq, pg)
        SchemaParity.assertMatches(s, p, emptyMap())
    }

    @Test
    fun `float defaults compare numerically`() {
        val pg = "CREATE TABLE f(id SERIAL PRIMARY KEY, x REAL NOT NULL DEFAULT 0.0)"

        fun sq(default: String) = "CREATE TABLE f(id INTEGER PRIMARY KEY, x REAL NOT NULL DEFAULT $default)"
        val (s, p) = run(sq("0"), pg)
        SchemaParity.assertMatches(s, p, emptyMap())
        assertContains(failure(sq("1"), pg, emptyMap()), "f.x")
    }

    @Test
    fun `a float column does not match a numeric one`() {
        val pg = "CREATE TABLE f(id SERIAL PRIMARY KEY, x NUMERIC(8,2) NOT NULL)"
        val sq = "CREATE TABLE f(id INTEGER PRIMARY KEY, x REAL NOT NULL)"
        assertContains(failure(sq, pg, emptyMap()), "f.x")
    }

    @Test
    fun `an override to float is refused as an unknown family naming the column`() {
        val pg = "CREATE TABLE f(id SERIAL PRIMARY KEY, x REAL)"
        val sq = "CREATE TABLE f(id INTEGER PRIMARY KEY, x TEXT)"
        val message = failure(sq, pg, mapOf("f.x" to "float"))
        assertContains(message, "f.x")
        assertContains(message, "unknown family float")
    }

    @Test
    fun `ScratchDdl strips imports and AS annotations into executable DDL`() {
        val file = File.createTempFile("scratch", ".sq")
        try {
            file.writeText(
                """
                import org.example.project.money.Decimal;
                CREATE TABLE t(id INTEGER PRIMARY KEY, amount TEXT AS Decimal NOT NULL, active INTEGER AS Boolean NOT NULL DEFAULT 1);
                """.trimIndent(),
            )
            val ddl = ScratchDdl.fromSq(file)
            assertFalse(ddl.contains("import") || ddl.contains(" AS "), ddl)
            val pg = EmbeddedPostgresServer.newDatabase()
            pg.connection.use { it.createStatement().execute(ddl) }
            assertContains(SchemaSnapshot.ofPostgres(pg).map { it.name }, "t")
        } finally {
            file.delete()
        }
    }

    @Test
    fun `uuid json and date families map from sqlite text`() {
        val pg = "CREATE TABLE t(id SERIAL PRIMARY KEY, u UUID NOT NULL, j JSONB, k JSON, d DATE)"
        val sq = "CREATE TABLE t(id INTEGER PRIMARY KEY, u TEXT NOT NULL, j TEXT, k TEXT, d TEXT)"
        val fams = mapOf("t.u" to "uuid", "t.j" to "json", "t.k" to "json", "t.d" to "date")
        val (s, p) = run(sq, pg)
        SchemaParity.assertMatches(s, p, fams)
    }

    @Test
    fun `unmapped text against jsonb fails naming the column`() {
        val pg = "CREATE TABLE t(id SERIAL PRIMARY KEY, j JSONB)"
        val sq = "CREATE TABLE t(id INTEGER PRIMARY KEY, j TEXT)"
        assertContains(failure(sq, pg, emptyMap()), "t.j")
    }

    private val nowPg =
        "CREATE TABLE n(id SERIAL PRIMARY KEY, a TIMESTAMPTZ NOT NULL DEFAULT now(), b TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)"
    private val nowFamilies = mapOf("n.a" to "timestamptz", "n.b" to "timestamp")

    private fun nowSqlite(
        a: String = INSTANT_NOW,
        b: String = LOCAL_NOW,
    ) = "CREATE TABLE n(id INTEGER PRIMARY KEY, a TEXT NOT NULL DEFAULT $a, b TEXT NOT NULL DEFAULT $b)"

    @Test
    fun `current-time defaults match only in the adapters' fixed-width form`() {
        val (s, p) = run(nowSqlite(), nowPg)
        SchemaParity.assertMatches(s, p, nowFamilies)
        // Extra outer parentheses and spacing do not matter.
        val (s2, p2) = run(nowSqlite(a = "((strftime( '%Y-%m-%dT%H:%M:%f' , 'now' ) || '000Z'))"), nowPg)
        SchemaParity.assertMatches(s2, p2, nowFamilies)
        assertContains(failure(nowSqlite(a = "'2026-01-01T00:00:00Z'"), nowPg, nowFamilies), "n.a")
    }

    @Test
    fun `a timestamptz column refuses every current-time spelling but the canonical one`() {
        // Three fraction digits, no fraction, no zone or a space separator: none is the adapter's text form,
        // so text order would disagree with time order against adapter-written values.
        listOf(
            "(strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))",
            "(strftime('%Y-%m-%dT%H:%M:%SZ', 'now'))",
            "CURRENT_TIMESTAMP",
            "(datetime('now'))",
            "(strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000')",
        ).forEach { spelling ->
            val message = failure(nowSqlite(a = spelling), nowPg, nowFamilies)
            assertContains(message, "n.a", message = "spelling $spelling")
            assertFalse("n.b" in message, "the canonical timestamp column must still match: $message")
        }
    }

    @Test
    fun `a timestamp column refuses every current-time spelling but the canonical one`() {
        listOf(
            "CURRENT_TIMESTAMP",
            "(datetime('now'))",
            "(strftime('%Y-%m-%d %H:%M:%S', 'now'))",
            "(strftime('%Y-%m-%dT%H:%M:%f', 'now'))",
            "(strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000Z')",
        ).forEach { spelling ->
            val message = failure(nowSqlite(b = spelling), nowPg, nowFamilies)
            assertContains(message, "n.b", message = "spelling $spelling")
            assertFalse("n.a" in message, "the canonical timestamptz column must still match: $message")
        }
    }

    @Test
    fun `unbalanced parentheses around a current-time default are not stripped`() {
        // `(x) || (y)` must not lose its first and last parenthesis and pass as `x) || (y`.
        val spelling = "((strftime('%Y-%m-%dT%H:%M:%f', 'now')) || ('000Z'))"
        assertContains(failure(nowSqlite(a = spelling), nowPg, nowFamilies), "n.a")
    }

    @Test
    fun `a text-stored family override on a non-TEXT SQLite column fails naming the column`() {
        listOf("uuid" to "UUID", "json" to "JSONB", "timestamp" to "TIMESTAMP", "timestamptz" to "TIMESTAMPTZ", "date" to "DATE", "decimal" to "NUMERIC(8,2)")
            .forEach { (family, pgType) ->
                val pg = "CREATE TABLE t(id SERIAL PRIMARY KEY, x $pgType)"
                val sq = "CREATE TABLE t(id INTEGER PRIMARY KEY, x INTEGER)"
                val message = failure(sq, pg, mapOf("t.x" to family))
                assertContains(message, "t.x", message = "family $family")
                assertContains(message, "TEXT", message = "family $family")
            }
    }

    @Test
    fun `a boolean override on a non-INTEGER SQLite column fails naming the column`() {
        val pg = "CREATE TABLE t(id SERIAL PRIMARY KEY, x BOOLEAN)"
        val sq = "CREATE TABLE t(id INTEGER PRIMARY KEY, x TEXT)"
        val message = failure(sq, pg, mapOf("t.x" to "boolean"))
        assertContains(message, "t.x")
        assertContains(message, "INTEGER")
    }

    private companion object {
        const val INSTANT_NOW = "(strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000Z')"
        const val LOCAL_NOW = "(strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000')"
    }
}
