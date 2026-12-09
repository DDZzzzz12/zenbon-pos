package org.example.project.database

import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.features.backup.data.service.RestoreStaging
import org.example.project.testutils.SchemaDump
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The step 5 drift guard (S5, decision D3): an UPGRADED install ends with exactly the schema of a FRESH one.
 *
 * - **fresh**: `db/baseline/postgres-baseline.sql` on an empty database, then `FlywayConfig.baselineAtLatest`, which is
 *   what a new shop gets;
 * - **upgraded**: the frozen v1.0.10 schema `db/restore-base/base_schema_v76.sql` (the oldest shape the chain upgrades,
 *   and the base the legacy restore uses), then the real V77…Vmax chain, as an in-place upgrade runs it.
 *
 * Compared in full: every column (type, size, nullability, default), every constraint as `pg_get_constraintdef`
 * prints it (primary keys, uniques, CHECKs, foreign keys with their delete and update actions), every foreign key as
 * JDBC reports it, and every index as `pg_get_indexdef` prints it (name, uniqueness, columns, ordering, predicate).
 * The one thing left out is a column's ordinal position: PostgreSQL appends a column an upgrade adds, and reordering
 * means rewriting the table (see V142's header). V142 is the migration that made the two shapes equal; a later
 * migration that is not mirrored in the baseline, or a baseline edit with no migration behind it, fails here.
 *
 * A third database covers installs older than v1.0.10, which ran V33..V76 as migrations and so carry the CHECK
 * constraints and the differently named unique constraints and indexes those created (the v76 base, a fresh v1.0.10
 * install, has neither): the base plus those objects, then the chain, must end with the fresh install's schema too.
 *
 * PostgreSQL only (embedded): the partial predicates and the CHECK definitions are the point.
 */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Fresh install (baseline) vs v76 base + V77…Vmax — identical schema (real PostgreSQL)")
class FreshVsUpgradedSchemaParityTest {
    private lateinit var fresh: List<String>
    private lateinit var upgraded: List<String>
    private lateinit var olderUpgraded: List<String>

    @BeforeAll
    fun buildAllSchemas() {
        val freshDb = EmbeddedPostgresServer.newDatabase()
        PostgresBaseline.apply(freshDb)
        FlywayConfig.baselineAtLatest(freshDb)
        fresh = schemaOf(freshDb)

        upgraded = schemaOf(upgradedThroughTheChain(extraBaseDdl = emptyList()))
        olderUpgraded = schemaOf(upgradedThroughTheChain(extraBaseDdl = PRE_V77_OBJECTS))
    }

    @Test
    @DisplayName("an upgraded install has exactly the fresh-install schema")
    fun upgradedEqualsFresh() = assertSameSchema("an upgraded install", upgraded)

    @Test
    @DisplayName("an install older than v1.0.10 (V33..V76's CHECKs and unique names) ends with the fresh-install schema too")
    fun olderUpgradedEqualsFresh() = assertSameSchema("an install upgraded from before v1.0.10", olderUpgraded)

    @Test
    @DisplayName("the comparison is not vacuous: the full schema, its CHECKs, FK actions and the V142 unique guards")
    fun comparisonIsNotVacuous() {
        assertTrue(fresh.count { it.startsWith("column ") } > 1000, "expected the full schema's columns")
        assertTrue(fresh.count { it.startsWith("indexdef ") } > 250, "expected the full schema's indexes")
        assertTrue(fresh.any { it.contains("type=f def=FOREIGN KEY") && it.contains("ON DELETE CASCADE") })
        assertEquals(
            KEPT_CHECKS,
            fresh.filter { it.contains(" type=c ") }.map { it.substringAfter("constraint ").substringBefore(" ") }.toSet(),
            "the fresh install declares exactly the CHECKs kept by D6",
        )
        assertTrue(
            upgraded.any { it.startsWith("indexdef tse_transaction_one_live_per_vorgang ") && it.contains("CREATE UNIQUE INDEX") },
            "the upgraded schema must carry unique tse_transaction_one_live_per_vorgang",
        )
        assertTrue(
            upgraded.any { it.startsWith("constraint tse_transaction.idx_tse_tx_serial_hex_tanr type=u ") },
            "the upgraded schema must carry the unique constraint idx_tse_tx_serial_hex_tanr",
        )
    }

    private fun assertSameSchema(
        what: String,
        upgradedSchema: List<String>,
    ) {
        val onlyUpgraded = upgradedSchema - fresh.toSet()
        val onlyFresh = fresh - upgradedSchema.toSet()
        assertTrue(
            onlyUpgraded.isEmpty() && onlyFresh.isEmpty(),
            "$what differs from a fresh install (${onlyUpgraded.size} line(s) only upgraded, ${onlyFresh.size} only fresh). " +
                "Every schema change needs a migration AND a regenerated baseline:\n" +
                onlyUpgraded.joinToString("\n") { "  upgraded only: $it" } + "\n" +
                onlyFresh.joinToString("\n") { "     fresh only: $it" },
        )
    }

    private fun upgradedThroughTheChain(extraBaseDdl: List<String>): DataSource {
        val db = EmbeddedPostgresServer.newDatabase()
        db.connection.use { conn ->
            conn.autoCommit = true
            conn.createStatement().use { st ->
                st.execute(baseSchemaSql())
                extraBaseDdl.forEach { st.execute(it) }
            }
        }
        val migrated = FlywayConfig.migrateFromBaseline(db, RestoreStaging.BASE_VERSION.toString())
        check(migrated.success && migrated.migrationsExecuted > 0) { "the V77..Vmax chain did not run on the v76 base" }
        return db
    }

    private fun schemaOf(db: DataSource): List<String> =
        db.connection.use { conn ->
            SchemaDump.postgresConstraints(conn) +
                SchemaDump.columnsAndIndexes(conn).map { if (it.startsWith("column ")) it.replace(ORDINAL_POSITION, "") else it } +
                SchemaDump.foreignKeys(conn) +
                indexDefinitions(conn)
        }

    /** `indexdef <name> <pg_get_indexdef>` for every index of the public schema, constraint-backed ones included. */
    private fun indexDefinitions(conn: Connection): List<String> =
        conn
            .createStatement()
            .use { st ->
                st
                    .executeQuery(
                        """
                        SELECT i.relname, pg_get_indexdef(ix.indexrelid)
                        FROM pg_index ix
                        JOIN pg_class i ON i.oid = ix.indexrelid
                        JOIN pg_class t ON t.oid = ix.indrelid
                        JOIN pg_namespace n ON n.oid = t.relnamespace
                        WHERE n.nspname = 'public'
                        """.trimIndent(),
                    ).use { rs ->
                        buildList {
                            while (rs.next()) add("indexdef ${rs.getString(1)} ${rs.getString(2).replace("public.", "")}")
                        }
                    }
            }.sorted()

    private fun baseSchemaSql(): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(BASE_SCHEMA)) { "$BASE_SCHEMA is missing" }
            .use { it.readBytes().decodeToString() }

    private companion object {
        const val BASE_SCHEMA = "db/restore-base/base_schema_v76.sql"

        /** A column line's ordinal position (see the class KDoc). */
        val ORDINAL_POSITION = Regex(" pos=\\d+$")

        /** The CHECK constraints a fresh install declares (V142, decision D6). */
        val KEPT_CHECKS =
            setOf(
                "update_settings.update_settings_singleton_chk",
                "update_settings.update_settings_token_pair_chk",
                "issue_report_settings.issue_report_settings_singleton_chk",
                "issue_report_settings.issue_report_settings_token_pair_chk",
                "employee_tip_payout.employee_tip_payout_method_entry",
                "item_transfer.item_transfer_shape_chk",
            )

        /**
         * What V33..V76 created and a fresh v1.0.10 install lacks, as those migrations wrote it: their CHECK constraints
         * and the unique constraints and indexes they named differently (an install older than v1.0.10).
         */
        val PRE_V77_OBJECTS =
            listOf(
                "CREATE UNIQUE INDEX uq_kassenbuch_linked_document ON kassenbuch_header (linked_document_id) WHERE linked_document_id IS NOT NULL",
                "CREATE UNIQUE INDEX idx_documents_file_path ON documents (file_path)",
                "CREATE UNIQUE INDEX idx_document_invoice_metadata_document_id ON document_invoice_metadata (pdf_document_id)",
                "CREATE UNIQUE INDEX idx_document_bank_statement_metadata_document_id ON document_bank_statement_metadata (pdf_document_id)",
                "CREATE UNIQUE INDEX uq_document_links_doc_bankstatement_new ON document_links (document_id, bank_statement_document_id)",
                "ALTER TABLE reservation_rules ADD CONSTRAINT reservation_rules_rule_date_key UNIQUE (rule_date)",
                "ALTER TABLE opening_hours_override ADD CONSTRAINT opening_hours_override_override_date_key UNIQUE (override_date)",
                "ALTER TABLE reservations ADD CHECK (party_size >= 1)",
                "ALTER TABLE opening_hours ADD CONSTRAINT chk_day_of_week CHECK (day_of_week BETWEEN 0 AND 6)",
                "ALTER TABLE combinable_tables ADD CONSTRAINT chk_ordered_pair CHECK (table_a_id < table_b_id)",
                "ALTER TABLE promotion ADD CONSTRAINT chk_discount_type CHECK (discount_type IN ('FIXED_AMOUNT', 'PERCENTAGE', 'FREE_ITEM'))",
                "ALTER TABLE promotion ADD CONSTRAINT chk_scope CHECK (scope IN ('ITEM_SPECIFIC', 'BILL_WIDE'))",
                "ALTER TABLE promotion ADD CONSTRAINT chk_discount_value_positive CHECK (discount_value > 0)",
                "ALTER TABLE promotion ADD CONSTRAINT chk_item_specific_has_product " +
                    "CHECK (scope != 'ITEM_SPECIFIC' OR target_product_id IS NOT NULL)",
                "ALTER TABLE bill_promotion ADD CONSTRAINT chk_deducted_amount_positive CHECK (deducted_amount > 0)",
                "ALTER TABLE scheduled_jobs ADD CONSTRAINT scheduled_jobs_frequency_chk CHECK (frequency IN ('DAILY', 'WEEKLY', 'MONTHLY'))",
                "ALTER TABLE scheduled_jobs ADD CONSTRAINT scheduled_jobs_weekly_chk CHECK ((frequency = 'WEEKLY') = (day_of_week IS NOT NULL))",
                "ALTER TABLE scheduled_jobs ADD CONSTRAINT scheduled_jobs_monthly_chk " +
                    "CHECK ((frequency = 'MONTHLY') = (day_of_month IS NOT NULL))",
                "ALTER TABLE scheduled_jobs ADD CONSTRAINT scheduled_jobs_dow_range_chk " +
                    "CHECK (day_of_week IS NULL OR (day_of_week BETWEEN 1 AND 7))",
                "ALTER TABLE scheduled_jobs ADD CONSTRAINT scheduled_jobs_dom_range_chk " +
                    "CHECK (day_of_month IS NULL OR day_of_month = -1 OR (day_of_month BETWEEN 1 AND 28))",
                "ALTER TABLE job_executions ADD CONSTRAINT job_executions_status_chk " +
                    "CHECK (status IN ('RUNNING', 'SUCCESS', 'FAILED', 'SKIPPED'))",
                "ALTER TABLE job_executions ADD CONSTRAINT job_executions_trigger_chk CHECK (trigger_source IN ('SCHEDULED', 'MANUAL'))",
                "ALTER TABLE datev_export_log ADD CONSTRAINT chk_export_type " +
                    "CHECK (export_type IN ('KASSENBUCH', 'AP_LEDGER', 'BUCHUNGSSTAPEL'))",
                "ALTER TABLE datev_export_log ADD CONSTRAINT chk_period CHECK (period_end > period_start)",
                "ALTER TABLE item_transfer ADD CONSTRAINT item_transfer_shape_chk CHECK ((order_item_id IS NULL) <> (order_item_ids IS NULL))",
                "ALTER TABLE datev_export_log ADD CONSTRAINT chk_export_source CHECK (source IN ('AUTO', 'MANUAL'))",
            )
    }
}
