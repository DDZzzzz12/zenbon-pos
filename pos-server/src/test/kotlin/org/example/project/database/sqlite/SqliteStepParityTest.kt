package org.example.project.database.sqlite

import org.example.project.database.DatabaseSchemaVersion
import org.example.project.database.InstallationSqliteSchema
import org.example.project.database.SqliteMigrationResources
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class SqliteStepParityTest {
    private fun flywayVersions(): Set<Int> {
        val dir = assertNotNull(javaClass.classLoader.getResource("db/migration"), "db/migration is not on the test classpath")
        return File(dir.toURI())
            .listFiles()
            .orEmpty()
            .mapNotNull {
                Regex("""^V(\d+)__.*\.sql$""")
                    .find(it.name)
                    ?.groupValues
                    ?.get(1)
                    ?.toInt()
            }.toSet()
    }

    private fun stepVersions(): Set<Int> = SqliteMigrationResources.load().map { it.version }.toSet()

    @Test
    fun `every Flyway migration above the baseline has a SQLite step file`() {
        val missing = flywayVersions().filter { it > InstallationSqliteSchema.BASELINE_VERSION } - stepVersions()
        assertEquals(
            emptyList(),
            missing.sorted().map {
                "Add pos-server/src/main/resources/db/sqlite-migration/V${it}__<description>.sql (a comment-only file if SQLite needs no change)"
            },
        )
    }

    @Test
    fun `no SQLite step exists for a version Flyway does not have`() {
        assertEquals(emptySet(), stepVersions() - flywayVersions())
    }

    @Test
    fun `step versions are contiguous from baseline plus one to CURRENT`() {
        assertEquals(
            ((InstallationSqliteSchema.BASELINE_VERSION + 1)..DatabaseSchemaVersion.CURRENT).toList(),
            stepVersions().sorted(),
        )
    }
}
