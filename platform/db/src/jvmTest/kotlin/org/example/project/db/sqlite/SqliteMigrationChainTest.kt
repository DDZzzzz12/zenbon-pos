package org.example.project.db.sqlite

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqliteMigrationChainTest {
    private val directory: File = Files.createTempDirectory("sqlite-chain").toFile()
    private val path = File(directory, "t.db").absolutePath
    private val driver: SqlDriver = SqliteDrivers.openFile(path)

    /** The chain's own driver: foreign key enforcement off from connection open, as the server's upgrade uses it. */
    private val migrationDriver: SqlDriver = SqliteDrivers.openFile(path, foreignKeys = false)

    @AfterEach
    fun cleanUp() {
        migrationDriver.close()
        driver.close()
        directory.deleteRecursively()
    }

    private fun exec(sql: String) {
        driver.execute(null, sql, 0)
    }

    private fun scalar(sql: String): Long =
        driver
            .executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0) ?: 0L else 0L) }, 0)
            .value

    private fun columns(table: String): List<String> =
        driver
            .executeQuery(
                null,
                "SELECT name FROM pragma_table_info('$table')",
                { c ->
                    val names = mutableListOf<String>()
                    while (c.next().value) names += c.getString(0)!!
                    QueryResult.Value(names)
                },
                0,
            ).value

    private fun step(
        version: Int,
        vararg sql: String,
    ) = SqliteMigrationStep(version, "s$version", sql.toList())

    private fun baseline(version: Int = 142) {
        exec("CREATE TABLE parent (id INTEGER PRIMARY KEY, name TEXT NOT NULL)")
        exec("CREATE TABLE child (id INTEGER PRIMARY KEY, parent_id INTEGER NOT NULL REFERENCES parent(id))")
        exec("INSERT INTO parent VALUES (1, 'a'), (2, 'b')")
        exec("INSERT INTO child VALUES (10, 1), (11, 2)")
        exec("PRAGMA user_version = $version")
    }

    @Test
    fun `plan returns the steps above from up to to in ascending order`() {
        val planned = SqliteMigrationChain.plan(142, 144, listOf(step(144), step(143), step(142), step(145)))
        assertEquals(listOf(143, 144), planned.map { it.version })
    }

    @Test
    fun `plan names the missing version on a gap`() {
        val e = assertFailsWith<IllegalStateException> { SqliteMigrationChain.plan(142, 145, listOf(step(143), step(145))) }
        assertTrue("144" in e.message!!, e.message)
    }

    @Test
    fun `plan rejects duplicate versions`() {
        val e = assertFailsWith<IllegalStateException> { SqliteMigrationChain.plan(142, 143, listOf(step(143), step(143))) }
        assertTrue("143" in e.message!!, e.message)
    }

    @Test
    fun `migrate applies every step and sets user_version to the target`() {
        baseline()
        SqliteMigrationChain.migrate(
            migrationDriver,
            142,
            144,
            listOf(step(143, "ALTER TABLE parent ADD COLUMN c1 TEXT"), step(144, "ALTER TABLE parent ADD COLUMN c2 TEXT")),
        )
        assertTrue(columns("parent").containsAll(listOf("c1", "c2")))
        assertEquals(144L, scalar("PRAGMA user_version"))
        assertEquals(1L, scalar("PRAGMA foreign_keys"))
    }

    @Test
    fun `a failing step leaves the file at the old version with no earlier step applied`() {
        baseline()
        val e =
            assertFailsWith<SqliteMigrationRefusal.StepFailed> {
                SqliteMigrationChain.migrate(
                    migrationDriver,
                    142,
                    144,
                    listOf(step(143, "ALTER TABLE parent ADD COLUMN c1 TEXT"), step(144, "THIS IS NOT SQL")),
                )
            }
        assertEquals(144, e.version)
        assertTrue("c1" !in columns("parent"))
        assertEquals(142L, scalar("PRAGMA user_version"))
        assertEquals(1L, scalar("PRAGMA foreign_keys"))
    }

    @Test
    fun `a table rebuild with a child table keeps its rows and passes the foreign key check`() {
        baseline()
        SqliteMigrationChain.migrate(
            migrationDriver,
            142,
            143,
            listOf(
                step(
                    143,
                    "CREATE TABLE parent_bak AS SELECT id, name FROM parent",
                    "DROP TABLE parent",
                    "CREATE TABLE parent (id INTEGER PRIMARY KEY, name TEXT NOT NULL, extra TEXT)",
                    "INSERT INTO parent (id, name) SELECT id, name FROM parent_bak",
                    "DROP TABLE parent_bak",
                ),
            ),
        )
        assertEquals(2L, scalar("SELECT COUNT(*) FROM parent"))
        assertEquals(2L, scalar("SELECT COUNT(*) FROM child"))
        assertEquals(0L, scalar("SELECT COUNT(*) FROM pragma_foreign_key_check"))
        assertEquals(1L, scalar("PRAGMA foreign_keys"))
        assertEquals(143L, scalar("PRAGMA user_version"))
    }

    @Test
    fun `a step that leaves a dangling foreign key is rolled back`() {
        baseline()
        assertFailsWith<SqliteMigrationRefusal.StepFailed> {
            SqliteMigrationChain.migrate(
                migrationDriver,
                142,
                143,
                listOf(
                    step(
                        143,
                        "CREATE TABLE parent_bak AS SELECT id, name FROM parent WHERE id = 1",
                        "DROP TABLE parent",
                        "CREATE TABLE parent (id INTEGER PRIMARY KEY, name TEXT NOT NULL)",
                        "INSERT INTO parent SELECT id, name FROM parent_bak",
                        "DROP TABLE parent_bak",
                    ),
                ),
            )
        }
        assertEquals(2L, scalar("SELECT COUNT(*) FROM parent"))
        assertEquals(142L, scalar("PRAGMA user_version"))
        assertEquals(1L, scalar("PRAGMA foreign_keys"))
    }

    @Test
    fun `migrate refuses from above the target and leaves the file untouched`() {
        baseline(150)
        val e = assertFailsWith<SqliteMigrationRefusal.TooNew> { SqliteMigrationChain.migrate(migrationDriver, 150, 143, listOf(step(143))) }
        assertEquals(150, e.found)
        assertEquals(150L, scalar("PRAGMA user_version"))
    }

    @Test
    fun `a missing step refuses without touching the file`() {
        baseline()
        assertFailsWith<SqliteMigrationRefusal.StepFailed> { SqliteMigrationChain.migrate(migrationDriver, 142, 144, listOf(step(143))) }
        assertEquals(142L, scalar("PRAGMA user_version"))
    }

    @Test
    fun `rebuilding a parent keeps its CASCADE child rows and SET NULL links`() {
        exec("CREATE TABLE parent (id INTEGER PRIMARY KEY, name TEXT NOT NULL)")
        exec("CREATE TABLE cascade_child (id INTEGER PRIMARY KEY, parent_id INTEGER NOT NULL REFERENCES parent(id) ON DELETE CASCADE)")
        exec("CREATE TABLE null_child (id INTEGER PRIMARY KEY, parent_id INTEGER REFERENCES parent(id) ON DELETE SET NULL)")
        exec("INSERT INTO parent VALUES (1, 'a'), (2, 'b')")
        exec("INSERT INTO cascade_child VALUES (10, 1), (11, 2)")
        exec("INSERT INTO null_child VALUES (20, 1), (21, 2)")
        exec("PRAGMA user_version = 142")
        SqliteMigrationChain.migrate(
            migrationDriver,
            142,
            143,
            listOf(
                step(
                    143,
                    "CREATE TABLE parent_bak AS SELECT id, name FROM parent",
                    "DROP TABLE parent",
                    "CREATE TABLE parent (id INTEGER PRIMARY KEY, name TEXT NOT NULL, extra TEXT)",
                    "INSERT INTO parent (id, name) SELECT id, name FROM parent_bak",
                    "DROP TABLE parent_bak",
                ),
            ),
        )
        assertEquals(2L, scalar("SELECT COUNT(*) FROM cascade_child"))
        assertEquals(2L, scalar("SELECT COUNT(*) FROM null_child WHERE parent_id IS NOT NULL"))
        assertEquals(0L, scalar("SELECT COUNT(*) FROM pragma_foreign_key_check"))
        assertEquals(1L, scalar("PRAGMA foreign_keys"))
    }

    @Test
    fun `migrate refuses a driver that enforces foreign keys`() {
        baseline()
        assertFailsWith<IllegalArgumentException> { SqliteMigrationChain.migrate(driver, 142, 143, listOf(step(143))) }
        assertEquals(142L, scalar("PRAGMA user_version"))
    }
}
