package org.example.project.database

import kotlinx.coroutines.runBlocking
import org.example.project.db.archive.ArchiveManifest
import org.example.project.db.archive.ArchiveRefusal
import org.example.project.db.archive.RestoreSteps
import org.example.project.db.archive.TableManifest
import org.example.project.features.backup.data.service.PostgresBackupEngine
import org.example.project.testutils.PostgresBoot
import org.example.project.testutils.PostgresTestDatabase
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The Postgres restore's manifest rules: integrity before the load, the same-version re-read after it, the version gate. */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresManifestRestoreTest {
    private lateinit var pg: PostgresTestDatabase
    private val engine by lazy { PostgresBackupEngine(LiveDataSourceProvider { DatabaseFactory.getDataSource() }) }

    @BeforeAll
    fun start() {
        pg = PostgresTestDatabase.start()
        PostgresBoot.setup(pg.freshDatabaseConfig())
    }

    @AfterAll
    fun stop() {
        PostgresBoot.teardown()
        pg.close()
    }

    @BeforeEach
    fun reset() {
        exec("DELETE FROM product_category WHERE id >= 900")
        exec(
            "INSERT INTO product_category (id, name, is_active, sort_position, updated_at, visibility) VALUES (901, 'archived', true, 1.5, now(), 'EVERYWHERE')",
        )
    }

    private fun exec(sql: String) =
        DatabaseFactory.getDataSource().connection.use { c ->
            // The pool hands out autoCommit=false connections (application.yaml); commit each seed statement.
            c.autoCommit = true
            c.createStatement().use { it.execute(sql) }
        }

    private fun names(): List<String> =
        DatabaseFactory.getDataSource().connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT name FROM product_category WHERE id >= 900 ORDER BY id").use { rs ->
                    generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
                }
            }
        }

    /** A backup of the current rows, stamped with this build's version (the test database has no Flyway history). */
    private fun backup(): InMemoryArchive =
        InMemoryArchive().also { archive ->
            archive.manifest = runBlocking { engine.write(archive) }.copy(schemaVersion = DatabaseSchemaVersion.CURRENT)
        }

    private fun ArchiveManifest.with(
        table: String,
        entry: TableManifest,
    ) = copy(tables = tables + (table to entry))

    @Test
    fun `a current archive restores and its manifest is verified`() {
        val archive = backup()
        exec("INSERT INTO product_category (id, name, is_active, sort_position, updated_at, visibility) VALUES (902, 'later', true, 1, now(), 'EVERYWHERE')")
        runBlocking { engine.restore(archive.source(), RestoreSteps.NONE) }
        assertEquals(listOf("archived"), names())
    }

    @Test
    fun `a manifest whose total differs is refused as damaged and the live rows remain`() {
        val archive = backup()
        exec("INSERT INTO product_category (id, name, is_active, sort_position, updated_at, visibility) VALUES (902, 'later', true, 1, now(), 'EVERYWHERE')")
        val entry = archive.manifest!!.tables.getValue("product_category")
        val forged = archive.manifest!!.with("product_category", entry.copy(totals = entry.totals + ("sort_position" to "0.00000")))
        val refusal = assertFailsWith<ArchiveRefusal.Damaged> { runBlocking { engine.restore(archive.source(manifest = forged), RestoreSteps.NONE) } }
        assertEquals("product_category", refusal.table)
        assertEquals(listOf("archived", "later"), names())
    }

    @Test
    fun `a load that cannot place a table's rows rolls back`() {
        val archive = backup()
        exec("INSERT INTO product_category (id, name, is_active, sort_position, updated_at, visibility) VALUES (902, 'later', true, 1, now(), 'EVERYWHERE')")
        // A table this database lacks: consistent with its manifest entry, so it passes the integrity check, but
        // the load has nowhere to put its row.
        val csv = archive.csv + ("zz_ghost" to "id\n1\n")
        val manifest = archive.manifest!!.with("zz_ghost", TableManifest(1, emptyMap()))
        val refusal =
            assertFailsWith<ArchiveRefusal.LoadMismatch> { runBlocking { engine.restore(archive.source(manifest = manifest, csv = csv), RestoreSteps.NONE) } }
        assertEquals("zz_ghost", refusal.table)
        assertEquals(listOf("archived", "later"), names())
    }

    @Test
    fun `an archive newer than this build is refused`() {
        val archive = backup()
        val newer = archive.manifest!!.copy(schemaVersion = DatabaseSchemaVersion.CURRENT + 1)
        val refusal =
            assertFailsWith<ArchiveRefusal.SchemaVersionMismatch> { runBlocking { engine.restore(archive.source(manifest = newer), RestoreSteps.NONE) } }
        assertEquals(DatabaseSchemaVersion.CURRENT + 1, refusal.archive)
        assertEquals(listOf("archived"), names())
    }

    @Test
    fun `an archive without a manifest still restores`() {
        val archive = backup()
        exec("INSERT INTO product_category (id, name, is_active, sort_position, updated_at, visibility) VALUES (902, 'later', true, 1, now(), 'EVERYWHERE')")
        runBlocking { engine.restore(archive.source(manifest = null), RestoreSteps.NONE) }
        assertEquals(listOf("archived"), names())
    }
}
