package org.example.project.db.testing

import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EmbeddedPostgresTemplateTest {
    private val builds = AtomicInteger()

    private fun build(dataSource: DataSource) {
        builds.incrementAndGet()
        dataSource.connection.use { it.createStatement().execute("CREATE TABLE item (id INT PRIMARY KEY, name TEXT NOT NULL)") }
    }

    private fun count(
        dataSource: DataSource,
        sql: String,
    ): Int = dataSource.connection.use { conn -> conn.createStatement().executeQuery(sql).use { rs -> rs.next().let { rs.getInt(1) } } }

    @Test
    fun `the template is built once and every copy starts from it on its own`() {
        val first = EmbeddedPostgresServer.newDatabaseFromTemplate("template_test", ::build)
        val second = EmbeddedPostgresServer.newDatabaseFromTemplate("template_test", ::build)
        assertEquals(1, builds.get(), "the template must be built once per JVM")

        first.connection.use { it.createStatement().execute("INSERT INTO item VALUES (1, 'a')") }

        assertEquals(1, count(first, "SELECT count(*) FROM item"))
        assertEquals(0, count(second, "SELECT count(*) FROM item"), "copies must not share rows")
        assertEquals(0, count(EmbeddedPostgresServer.newDatabaseFromTemplate("template_test", ::build), "SELECT count(*) FROM item"))
    }

    @Test
    fun `a dropped copy is gone, even with a connection still open`() {
        val copy = EmbeddedPostgresServer.newDatabaseFromTemplate("template_drop_test", ::build)
        val open = copy.connection
        EmbeddedPostgresServer.dropDatabase(copy)
        runCatching { open.close() }

        assertFailsWith<SQLException> { copy.connection.use { } }
        val next = EmbeddedPostgresServer.newDatabaseFromTemplate("template_drop_test", ::build)
        assertEquals(0, count(next, "SELECT count(*) FROM item"), "the template must survive a dropped copy")
    }

    @Test
    fun `a template name must be a plain identifier`() {
        assertFailsWith<IllegalArgumentException> { EmbeddedPostgresServer.newDatabaseFromTemplate("bad name; DROP", ::build) }
    }
}
