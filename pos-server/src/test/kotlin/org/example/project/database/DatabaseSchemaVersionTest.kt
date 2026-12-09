package org.example.project.database

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class DatabaseSchemaVersionTest {
    @Test
    fun `CURRENT is the highest Flyway migration on the classpath`() {
        val dir = assertNotNull(javaClass.classLoader.getResource("db/migration"), "db/migration is not on the test classpath")
        val highest =
            File(dir.toURI())
                .listFiles()
                .orEmpty()
                .mapNotNull {
                    Regex("""^V(\d+)__.*\.sql$""")
                        .find(it.name)
                        ?.groupValues
                        ?.get(1)
                        ?.toInt()
                }.max()
        assertEquals(
            highest,
            DatabaseSchemaVersion.CURRENT,
            "A migration was added: set DatabaseSchemaVersion.CURRENT to $highest (it is the schema version every archive and SQLite file carries), and add pos-server/src/main/resources/db/sqlite-migration/V${highest}__<description>.sql (a comment-only file if SQLite needs no change)",
        )
    }
}
