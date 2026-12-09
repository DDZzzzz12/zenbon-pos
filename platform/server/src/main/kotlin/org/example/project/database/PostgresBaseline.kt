package org.example.project.database

import javax.sql.DataSource

/**
 * The fresh-install PostgreSQL schema as one SQL file (step 5, decision D2): exactly what a new install builds at
 * [version], without `flyway_schema_history`, which `FlywayConfig.baselineAtLatest` creates afterwards. No seed rows.
 *
 * Since step 5 S6 the boot applies it to an empty database (`BootSchema` in the host). It was generated from the
 * Exposed boot until then and is edited by hand next to each migration since. The tests that keep it honest are
 * `PostgresBaselineVersionTest` and `PostgresBaselineTest` in `pos-server`. It lives outside `db/migration`, so Flyway
 * never runs it.
 */
object PostgresBaseline {
    /** Classpath location of the baseline. */
    const val RESOURCE: String = "db/baseline/postgres-baseline.sql"

    /** The header line that names the schema version the file builds. */
    const val VERSION_PREFIX: String = "-- schema-version: "

    /** The whole file. */
    fun sql(): String =
        checkNotNull(PostgresBaseline::class.java.classLoader.getResourceAsStream(RESOURCE)) { "$RESOURCE is not on the classpath" }
            .use { it.readBytes().decodeToString() }

    /** The schema version the file builds, from its `-- schema-version:` header. */
    fun version(): Int = versionOf(sql())

    /** The version in the `-- schema-version:` header of [text], a baseline file's content. */
    fun versionOf(text: String): Int {
        val line =
            text.lineSequence().firstOrNull { it.startsWith(VERSION_PREFIX) }
                ?: error("baseline has no '$VERSION_PREFIX' header line")
        return line.removePrefix(VERSION_PREFIX).trim().toInt()
    }

    /** Runs the baseline on [dataSource], which must hold an empty database, in one transaction. */
    fun apply(dataSource: DataSource) = applyText(dataSource, sql())

    /** Runs [text], a baseline file's content, on [dataSource] in one transaction. */
    fun applyText(
        dataSource: DataSource,
        text: String,
    ) {
        dataSource.connection.use { conn ->
            val autoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                conn.createStatement().use { it.execute(text) }
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            } finally {
                conn.autoCommit = autoCommit
            }
        }
    }
}
