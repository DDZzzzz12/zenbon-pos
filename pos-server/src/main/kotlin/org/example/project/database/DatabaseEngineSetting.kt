package org.example.project.database

import org.example.project.database.boot.StartupRefused
import org.example.project.utils.config.AppConfig

/**
 * Reads `database.engine` (env `DATABASE_ENGINE`, default `postgres`) from the same YAML/environment source as
 * `database.mode`, the only configuration readable before a database exists, and turns it into a [DatabaseBootConfig].
 *
 * Case and surrounding blanks are tolerated and an empty value means the default; anything else other than
 * `postgres` or `sqlite` is refused, never silently mapped to Postgres. `sqlite` with an explicit
 * `DATABASE_MODE=external` is refused; `embedded` (also the unset default) is ignored, because the default cannot be
 * told from a deliberate value. The key is a boot setting: it never reads the test harness's engine property.
 */
object DatabaseEngineSetting {
    private const val ENGINE_KEY = "database.engine"
    private const val MODE_KEY = "database.mode"
    private const val SQLITE_PATH_KEY = "database.sqlite.path"
    private const val POSTGRES_DATA_DIR_KEY = "database.embedded.dataDirectory"
    private const val MODE_ENV = "DATABASE_MODE"

    /**
     * @param config the loaded application configuration
     * @param env the process environment, injectable for tests; only `DATABASE_MODE` is read from it, because the YAML
     *   has already substituted the default into `database.mode`
     * @throws StartupRefused with the German text S1 (unknown engine) or S2 (`sqlite` with explicit `external`)
     */
    fun resolve(
        config: AppConfig,
        env: Map<String, String> = System.getenv(),
    ): DatabaseBootConfig {
        val configured = readString(config, ENGINE_KEY).trim()
        return when (configured.lowercase().ifEmpty { "postgres" }) {
            "postgres" -> DatabaseBootConfig.Postgres(DatabaseMode.valueOf(readString(config, MODE_KEY, "embedded").trim().uppercase()))
            "sqlite" -> sqlite(config, env)
            else -> throw StartupRefused(SqliteRefusalMessage.unknownEngine(configured), emptyList())
        }
    }

    private fun sqlite(
        config: AppConfig,
        env: Map<String, String>,
    ): DatabaseBootConfig.Sqlite {
        if (env[MODE_ENV]?.trim().equals("external", ignoreCase = true)) {
            throw StartupRefused(SqliteRefusalMessage.externalMode(), emptyList())
        }
        return DatabaseBootConfig.Sqlite(
            readString(config, SQLITE_PATH_KEY).trim(),
            readString(config, POSTGRES_DATA_DIR_KEY).trim(),
        )
    }

    private fun readString(
        config: AppConfig,
        path: String,
        default: String = "",
    ): String = if (config.hasPath(path)) config.getString(path) else default
}
