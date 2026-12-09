package org.example.project.database

import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.features.backup.data.service.RestoreStaging
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.sql.Connection
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The step 5 S6 drift check (T4) on real PostgreSQL: a fresh install and a chain-upgraded install report nothing, and one
 * injected difference of each kind is reported with a stable text. Report only: the check must not change the database.
 */
@Tag("postgres")
@DisplayName("SchemaDriftCheck against the baseline snapshot (real PostgreSQL)")
class SchemaDriftCheckPostgresTest {
    @AfterEach
    fun clearHolder() = DriftReportHolder.clear()

    private fun freshDatabase(): DataSource =
        EmbeddedPostgresServer.newDatabase().also {
            PostgresBaseline.apply(it)
            FlywayConfig.baselineAtLatest(it)
        }

    private fun execute(
        db: DataSource,
        sql: String,
    ) = db.connection.use { c -> c.createStatement().use { it.execute(sql) } }

    @Test
    @DisplayName("baseline + baselineAtLatest has zero differences, and the report lands in the holder")
    fun freshInstallIsClean() {
        assertNull(DriftReportHolder.current())
        val report = SchemaDriftCheck.run(freshDatabase())
        assertTrue(report.differences.isEmpty(), report.differences.joinToString("\n") { it.text() })
        assertTrue(report.isClean)
        assertEquals("Schema drift: 0", report.healthLine())
        assertEquals(report, DriftReportHolder.current())
    }

    @Test
    @DisplayName("a v76 base + the V77..Vmax chain has zero differences")
    fun chainUpgradedInstallIsClean() {
        val db = EmbeddedPostgresServer.newDatabase()
        val base =
            checkNotNull(javaClass.classLoader.getResourceAsStream("db/restore-base/base_schema_v76.sql")) { "base schema missing" }
                .use { it.readBytes().decodeToString() }
        execute(db, base)
        val migrated = FlywayConfig.migrateFromBaseline(db, RestoreStaging.BASE_VERSION.toString())
        check(migrated.success && migrated.migrationsExecuted > 0) { "the chain did not run" }
        val report = SchemaDriftCheck.run(db)
        assertTrue(report.differences.isEmpty(), report.differences.joinToString("\n") { it.text() })
    }

    @Test
    @DisplayName("a dropped index is reported as a missing index")
    fun droppedIndex() {
        val db = freshDatabase()
        val index =
            db.connection.use { c ->
                c.createStatement().use { st ->
                    st
                        .executeQuery(
                            "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' " +
                                "AND indexname NOT IN (SELECT conname FROM pg_constraint) ORDER BY indexname LIMIT 1",
                        ).use { rs ->
                            rs.next()
                            rs.getString(1)
                        }
                }
            }
        execute(db, "DROP INDEX $index")
        val report = SchemaDriftCheck.run(db)
        assertEquals(1, report.count, report.differences.joinToString("\n") { it.text() })
        val difference = report.differences.single()
        assertEquals(DriftKind.INDEX, difference.kind)
        assertEquals(index, difference.subject)
        assertTrue(difference.text().startsWith("index: $index (missing: CREATE "), difference.text())
    }

    @Test
    @DisplayName("an added column is reported as an extra column")
    fun addedColumn() {
        val db = freshDatabase()
        execute(db, "ALTER TABLE cost_center ADD COLUMN drift_probe text")
        val report = SchemaDriftCheck.run(db)
        assertEquals(listOf("extra column: cost_center.drift_probe (extra)"), report.differences.map { it.text() })
        assertEquals("Schema drift: 1", report.healthLine())
    }

    @Test
    @DisplayName("a changed default is reported as a column default difference")
    fun changedDefault() {
        val db = freshDatabase()
        execute(db, "ALTER TABLE cost_center ALTER COLUMN is_active SET DEFAULT FALSE")
        val report = SchemaDriftCheck.run(db)
        assertEquals(
            listOf("column default: cost_center.is_active (expected default true, found default false)"),
            report.differences.map { it.text() },
        )
    }

    @Test
    @DisplayName("a dropped foreign key is reported as a missing foreign key")
    fun droppedForeignKey() {
        val db = freshDatabase()
        execute(db, "ALTER TABLE room_element DROP CONSTRAINT fk_room_element_location_type_id__id")
        val report = SchemaDriftCheck.run(db)
        assertEquals(1, report.count, report.differences.joinToString("\n") { it.text() })
        val difference = report.differences.single()
        assertEquals(DriftKind.FOREIGN_KEY, difference.kind)
        assertEquals("room_element.fk_room_element_location_type_id__id", difference.subject)
        assertTrue(difference.text().startsWith("foreign key: room_element.fk_room_element_location_type_id__id (missing: FOREIGN KEY"))
    }

    @Test
    @DisplayName("a dropped table is reported once, without its columns, indexes or constraints")
    fun droppedTable() {
        val db = freshDatabase()
        execute(db, "DROP TABLE cost_center CASCADE")
        val report = SchemaDriftCheck.run(db)
        val tableLines = report.differences.filter { it.kind == DriftKind.MISSING_TABLE }
        assertEquals(listOf("missing table: cost_center (missing)"), tableLines.map { it.text() })
        assertTrue(report.differences.none { it.kind == DriftKind.MISSING_COLUMN })
        assertTrue(report.differences.none { it.subject.startsWith("cost_center.") })
    }

    @Test
    @DisplayName("the check never writes: the schema is the same before and after, drifted or not")
    fun neverWrites() {
        val db = freshDatabase()
        execute(db, "ALTER TABLE cost_center ADD COLUMN drift_probe text")
        val before = SchemaFingerprint.lines(db)
        SchemaDriftCheck.run(db)
        assertEquals(before, SchemaFingerprint.lines(db))
    }

    @Test
    @DisplayName("an unreadable database is a report with a failure, not an exception")
    fun failureIsAReport() {
        val db = freshDatabase()
        val broken =
            object : DataSource by db {
                override fun getConnection(): Connection = error("no connection")

                override fun getConnection(
                    username: String?,
                    password: String?,
                ): Connection = error("no connection")
            }
        val report = SchemaDriftCheck.run(broken)
        assertNotNull(report.failure)
        assertEquals("Schema drift: unknown", report.healthLine())
    }
}
