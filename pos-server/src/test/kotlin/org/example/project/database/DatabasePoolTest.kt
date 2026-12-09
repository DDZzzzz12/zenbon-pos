package org.example.project.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.postgresql.ds.PGSimpleDataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Step 5, S6/T3: the pool factory's flag, auto-commit and the engine's refusal of a URL-borne `stringtype=varchar`. */
@Tag("testdb")
class DatabasePoolTest {
    @Test
    fun `the stringtype property is added when the flag is on`() {
        val config = DatabasePool.configure(HikariConfig(), unspecifiedStrings = true)

        assertEquals("unspecified", config.dataSourceProperties[DatabasePool.STRINGTYPE_PROPERTY])
    }

    @Test
    fun `production pools carry the property by default`() {
        assertTrue(DatabasePool.UNSPECIFIED_STRINGS_IN_PRODUCTION)
        assertEquals("unspecified", DatabasePool.configure(HikariConfig()).dataSourceProperties[DatabasePool.STRINGTYPE_PROPERTY])
        assertNull(DatabasePool.configure(HikariConfig(), unspecifiedStrings = false).dataSourceProperties[DatabasePool.STRINGTYPE_PROPERTY])
    }

    @Test
    fun `auto-commit follows the argument and, without the flag, the config's own value`() {
        assertFalse(DatabasePool.configure(HikariConfig(), autoCommit = false).isAutoCommit)
        assertTrue(DatabasePool.configure(HikariConfig(), autoCommit = true).isAutoCommit)
        assertFalse(DatabasePool.configure(HikariConfig().apply { isAutoCommit = false }, unspecifiedStrings = false).isAutoCommit)
        assertTrue(DatabasePool.configure(HikariConfig().apply { isAutoCommit = false }).isAutoCommit, "production forces auto-commit on")
    }

    @Test
    fun `the engine pool defaults to auto-commit true, which SQLDelight's driver requires`() {
        val config = DatabasePool.configure(HikariConfig().apply { isAutoCommit = false }, unspecifiedStrings = true)

        assertTrue(config.isAutoCommit)
    }

    @Test
    fun `a pool with the flag on gives the engine a working stringtype unspecified connection`() {
        val ds = EmbeddedPostgresServer.newDatabase(stringTypeUnspecified = false) as PGSimpleDataSource
        try {
            HikariDataSource(poolOn(ds, "ApplicationName=pool-test")).use { PostgresEngine(it).close() }
        } finally {
            EmbeddedPostgresServer.dropDatabase(ds)
        }
    }

    @Test
    fun `a URL-borne stringtype varchar wins over the property and the engine refuses with its message`() {
        val ds = EmbeddedPostgresServer.newDatabase(stringTypeUnspecified = false) as PGSimpleDataSource
        try {
            HikariDataSource(poolOn(ds, "stringtype=varchar")).use {
                val e = assertFailsWith<IllegalArgumentException> { PostgresEngine(it) }
                assertTrue("stringtype=unspecified" in e.message!!)
            }
        } finally {
            EmbeddedPostgresServer.dropDatabase(ds)
        }
    }

    private fun poolOn(
        ds: PGSimpleDataSource,
        urlQuery: String,
    ): HikariConfig =
        DatabasePool.configure(
            HikariConfig().apply {
                jdbcUrl = "jdbc:postgresql://localhost:${ds.portNumbers.single()}/${ds.databaseName}?$urlQuery"
                username = "postgres"
                maximumPoolSize = 2
                minimumIdle = 0
            },
            unspecifiedStrings = true,
        )
}
