package org.example.project.db

import org.example.project.database.PostgresBaseline
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Proves the four self-referencing FKs of [AccountingPgSchema] exist, match production (a copy of the fresh-install
 * baseline, `db/baseline/postgres-baseline.sql`), and are enforced.
 */
class AccountingPgSchemaTest {
    private fun helperDatabase(): DataSource = EmbeddedPostgresServer.newDatabase().also { AccountingPgSchema.create(it) }

    private fun selfFks(dataSource: DataSource): Map<String, String> =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement
                    .executeQuery(
                        "SELECT conname, pg_get_constraintdef(oid) FROM pg_constraint " +
                            "WHERE contype = 'f' AND conrelid = confrelid ORDER BY conname",
                    ).use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) } }
            }
        }

    @Test
    fun `the helper's self-referencing FKs equal production's by name and definition`() {
        val production = EmbeddedPostgresServer.newDatabaseFromTemplate("baseline", PostgresBaseline::apply)

        val expected = selfFks(production).filterKeys { it in AccountingPgSchema.SELF_REFERENCING_FKS }
        assertEquals(AccountingPgSchema.SELF_REFERENCING_FKS.keys, expected.keys, "production lacks a self-referencing FK")
        assertEquals(expected, selfFks(helperDatabase()).filterKeys { it in AccountingPgSchema.SELF_REFERENCING_FKS })
    }

    @Test
    fun `a business partner pointing at a missing merge target is a foreign key violation`() {
        val dataSource = helperDatabase()
        val errors = PostgresEngine(dataSource).errors
        dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("INSERT INTO shop_info (shop_id) VALUES (1)") }
            val failure =
                assertFailsWith<SQLException> {
                    connection.createStatement().use {
                        it.execute(
                            "INSERT INTO business_partner (shop_id, \"name\", normalized_name, merged_into_partner_id, created_at) " +
                                "VALUES (1, 'A', 'a', 424242, '2026-11-08 10:00:00')",
                        )
                    }
                }
            assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, errors.kindOf(failure))
        }
    }
}
