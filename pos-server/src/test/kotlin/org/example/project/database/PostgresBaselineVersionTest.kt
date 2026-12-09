package org.example.project.database

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A new migration bumps `DatabaseSchemaVersion.CURRENT` (`DatabaseSchemaVersionTest`), and this fails until the
 * baseline is updated to that version, so the fresh-install schema cannot fall behind the migrations.
 */
class PostgresBaselineVersionTest {
    @Test
    fun `the baseline is at the current schema version`() {
        assertEquals(
            DatabaseSchemaVersion.CURRENT,
            PostgresBaseline.version(),
            "${PostgresBaseline.RESOURCE} is at an older schema version: update it with the migration (see PostgresBaselineTest)",
        )
    }
}
