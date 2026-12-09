package org.example.project.testutils

import kotlinx.datetime.TimeZone
import org.example.project.core.config.TimezoneConfig
import org.example.project.utils.formatter.TimeProvider
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * `initDB` registers [TimezoneConfig] as the global time provider; [PostgresBoot.teardown] must undo that, or the next
 * test class in the JVM runs on the previous class's provider and its zone cache.
 */
@Tag("postgres")
class PostgresBootTeardownTest {
    private fun currentProvider(): Any =
        Class
            .forName("org.example.project.utils.formatter.TimeUtilsKt")
            .getDeclaredField("timeProvider")
            .apply { isAccessible = true }
            .get(null)

    private val cacheField =
        TimezoneConfig::class.java
            .getDeclaredField("cachedTimeZone")
            .apply { isAccessible = true }

    @Test
    fun `teardown restores the system time provider and empties the timezone cache`() {
        PostgresTestDatabase.start().use { pg ->
            PostgresBoot.setup(pg.freshDatabaseConfig())
            assertNotSame(TimeProvider.SYSTEM_DEFAULT, currentProvider(), "initDB should have registered TimezoneConfig")
            cacheField.set(TimezoneConfig, TimeZone.of("Pacific/Auckland"))

            PostgresBoot.teardown()

            assertSame(TimeProvider.SYSTEM_DEFAULT, currentProvider())
            assertNull(cacheField.get(TimezoneConfig))
        }
    }
}
