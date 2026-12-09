package org.example.project.database

import com.zaxxer.hikari.HikariConfig

/**
 * The one place that decides how the server's Hikari pool is configured, shared by the production pool
 * ([org.example.project.infrastructure.plugins.createDataSource], the embedded-database pool) and the test pool
 * (`TestDbHandle`), so a setting cannot differ between tests and production.
 *
 * Step 5, S6. The engine ([org.example.project.db.postgres.PostgresEngine]) needs `stringtype=unspecified` and an
 * auto-commit pool; since the boot switch (T8) every pool of the server is built this way.
 */
object DatabasePool {
    /** pgjdbc connection property that sends text parameters untyped so Postgres resolves them from context. */
    const val STRINGTYPE_PROPERTY = "stringtype"
    const val STRINGTYPE_UNSPECIFIED = "unspecified"

    /** On since the S6 boot switch: the engine is the only database access, so every pool sends text parameters untyped. */
    const val UNSPECIFIED_STRINGS_IN_PRODUCTION = true

    /**
     * Applies the common pool settings to [config] and returns it.
     *
     * @param unspecifiedStrings adds `stringtype=unspecified` as a data-source property (pgjdbc treats it as a
     *   connection property; a URL-borne `stringtype=varchar` wins over it, which the engine then refuses).
     * @param autoCommit the pool's auto-commit. The engine's JDBC driver (SQLDelight) **requires `true`** on every
     *   connection it borrows and throws "Expected autoCommit to be true by default" otherwise (spike, S6/T3), and
     *   toggles it itself per transaction, so the default is `true` when [unspecifiedStrings] is on (the engine
     *   pool, i.e. every production pool) and the config's own value otherwise.
     */
    fun configure(
        config: HikariConfig,
        unspecifiedStrings: Boolean = UNSPECIFIED_STRINGS_IN_PRODUCTION,
        autoCommit: Boolean = unspecifiedStrings || config.isAutoCommit,
    ): HikariConfig =
        config.apply {
            isAutoCommit = autoCommit
            if (unspecifiedStrings) {
                addDataSourceProperty(STRINGTYPE_PROPERTY, STRINGTYPE_UNSPECIFIED)
            }
        }
}
