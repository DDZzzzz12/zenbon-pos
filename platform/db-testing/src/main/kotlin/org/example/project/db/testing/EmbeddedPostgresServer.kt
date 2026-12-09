package org.example.project.db.testing

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import org.postgresql.ds.PGSimpleDataSource
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * One embedded Postgres per JVM (ephemeral port, started lazily); every call gets its own fresh database.
 *
 * Templates: [newDatabaseFromTemplate] builds a named template database once per JVM and hands out copies of it
 * (`CREATE DATABASE … TEMPLATE`), so a schema that takes seconds to build costs one file copy per test.
 */
object EmbeddedPostgresServer {
    private val counter = AtomicInteger()
    private val builtTemplates = mutableSetOf<String>()
    private val identifier = Regex("[a-z][a-z0-9_]*")
    private val systemDatabases = setOf("postgres", "template0", "template1")

    private val server: EmbeddedPostgres by lazy {
        EmbeddedPostgres.builder().start().also { started ->
            Runtime.getRuntime().addShutdownHook(Thread { runCatching { started.close() } })
        }
    }

    /** [stringTypeUnspecified] = false yields a plain driver setup, for tests that prove such a setup is refused. */
    fun newDatabase(stringTypeUnspecified: Boolean = true): DataSource {
        val name = nextName("test_db")
        execute("CREATE DATABASE $name")
        return dataSourceFor(name, stringTypeUnspecified)
    }

    /**
     * A new database copied from the template [template]. The first call in this JVM creates the template and runs
     * [build] on it (later calls ignore [build]); the template must not be connected to while it is copied, so [build]
     * must close every connection it opens. [template] is a lower-case SQL identifier; a template is keyed by name only, so
     * two callers that build different schemas must use different names.
     */
    fun newDatabaseFromTemplate(
        template: String,
        build: (DataSource) -> Unit,
    ): DataSource {
        require(identifier.matches(template)) { "template name must be a lower-case SQL identifier: $template" }
        val name = nextName("${template}_copy")
        synchronized(builtTemplates) {
            if (template !in builtTemplates) {
                execute("DROP DATABASE IF EXISTS $template")
                execute("CREATE DATABASE $template")
                build(dataSourceFor(template, stringTypeUnspecified = true))
                builtTemplates += template
            }
            execute("CREATE DATABASE $name TEMPLATE $template")
        }
        return dataSourceFor(name, stringTypeUnspecified = true)
    }

    /**
     * Drops the database [dataSource] points at, closing any connection still open to it. Only a database this object
     * handed out: never a template or a system database, and only on this server.
     */
    fun dropDatabase(dataSource: DataSource) {
        val source = dataSource as PGSimpleDataSource
        val name = source.databaseName
        require(name != null && identifier.matches(name) && name !in systemDatabases) { "not a dropable database: $name" }
        require(source.portNumbers.contentEquals(intArrayOf(server.port))) { "$name is not on this server" }
        synchronized(builtTemplates) {
            require(name !in builtTemplates) { "$name is a template" }
        }
        execute("DROP DATABASE IF EXISTS $name WITH (FORCE)")
    }

    private fun nextName(prefix: String): String = "${prefix}_${counter.incrementAndGet()}_${System.nanoTime()}"

    private fun execute(sql: String) {
        server.postgresDatabase.connection.use { it.createStatement().execute(sql) }
    }

    private fun dataSourceFor(
        name: String,
        stringTypeUnspecified: Boolean,
    ): PGSimpleDataSource =
        PGSimpleDataSource().apply {
            serverNames = arrayOf("localhost")
            portNumbers = intArrayOf(server.port)
            databaseName = name
            user = "postgres"
            // Text parameters are typed by the server (numeric, timestamp), not sent as varchar.
            if (stringTypeUnspecified) stringType = "unspecified"
        }
}
