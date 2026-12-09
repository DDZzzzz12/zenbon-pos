package org.example.project.database

import org.example.project.db.archive.ArchiveCatalogTsv
import org.example.project.features.backup.data.service.PostgresArchiveShape
import org.example.project.testutils.PostgresBoot
import org.example.project.testutils.PostgresTestDatabase
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import kotlin.test.assertEquals

/**
 * `db/archive-columns.tsv` is the archive's column catalog: the family and scale of every column, which a SQLite
 * file cannot tell from its declared types. It must describe exactly the schema a fresh install builds. On a
 * difference the expected file is written to `pos-server/build/archive-columns.expected.tsv`; review it and copy it
 * over the resource.
 */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ArchiveCatalogSnapshotPostgresTest {
    private lateinit var pg: PostgresTestDatabase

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

    @Test
    fun `archive-columns tsv matches a fresh install`() {
        val actual = DatabaseFactory.getDataSource().connection.use { ArchiveCatalogTsv.print(PostgresArchiveShape.catalog(it)) }
        val resource = requireNotNull(javaClass.classLoader.getResource("db/archive-columns.tsv")) { "db/archive-columns.tsv is missing" }.readText()
        val stored = ArchiveCatalogTsv.print(ArchiveCatalogTsv.parse(resource))
        if (stored != actual) File("build/archive-columns.expected.tsv").writeText(HEADER + actual)
        assertEquals(stored, actual, "db/archive-columns.tsv is stale; the expected file is pos-server/build/archive-columns.expected.tsv")
    }

    private companion object {
        const val HEADER =
            "# The archive column catalog: table, column, family, scale (DECIMAL), primary-key ordinal.\n" +
                "# Generated from a fresh install by ArchiveCatalogSnapshotPostgresTest; do not edit by hand.\n"
    }
}
