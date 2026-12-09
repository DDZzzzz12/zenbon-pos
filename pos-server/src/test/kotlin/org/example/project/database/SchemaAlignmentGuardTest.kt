package org.example.project.database

import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.features.backup.data.service.RestoreStaging
import org.example.project.testutils.SourceRoots
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import java.sql.Connection
import javax.sql.DataSource
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * V142 (step 5 S5) checks the data before it aligns anything, and refuses with one message naming every conflict
 * instead of failing half-way. Each test builds an install upgraded to the version just below V142 (the v76 base plus
 * the chain), plants rows, then runs the rest of the chain for real. The read-only data check script next to the S5
 * plan runs the same checks; it is run here against a conflicting and a clean database, and its rule lists must be
 * V142's.
 */
@Tag("postgres")
@DisplayName("V142 schema alignment — refuses on conflicting data, read-only data check (real PostgreSQL)")
class SchemaAlignmentGuardTest {
    @Test
    @DisplayName("every kind of conflict stops the update with one readable message and changes nothing")
    fun conflictsStopTheUpdate() {
        val db = installBelowGuard()
        db.connection.use { plantConflicts(it) }

        val failure = assertFailsWith<Exception> { flyway(db, target = null).migrate() }
        val message = generateSequence(failure as Throwable?) { it.cause?.takeIf { cause -> cause !== it } }.mapNotNull { it.message }.joinToString("\n")

        // Ten, one per planted row. The rows' dummy references (employee, table session, Z-Bon) are not counted: their
        // foreign keys already have the fresh shape, and V142 validates only a foreign key it re-creates.
        assertContains(message, "V142 Schemaabgleich: Das Update wurde angehalten, es wurde nichts geändert. 10 Konflikt(e)", message = message)
        assertContains(message, "tse_transaction: 1 Vorgang/Vorgänge haben mehr als eine gültige TSE-Transaktion", message = message)
        assertContains(message, "BILL/42 x2", message = message)
        assertContains(message, "tse_transaction: 1 Wert(e) von (tse_serial_hex, transaction_number) kommen mehrfach vor", message = message)
        assertContains(
            message,
            "zbon_promotion_summary.zbon_id: 1 Zeile(n) verweisen auf nicht vorhandene Einträge in zbon.zbon_id (Werte: 987654)",
            message = message,
        )
        assertContains(message, "update_settings: 1 Zeile(n) verletzen die Regel update_settings_singleton_chk", message = message)
        assertContains(message, "update_settings: 1 Zeile(n) verletzen die Regel update_settings_token_pair_chk", message = message)
        assertContains(message, "issue_report_settings: 1 Zeile(n) verletzen die Regel issue_report_settings_singleton_chk", message = message)
        assertContains(message, "issue_report_settings: 1 Zeile(n) verletzen die Regel issue_report_settings_token_pair_chk", message = message)
        assertContains(message, "employee_tip_payout: 1 Zeile(n) verletzen die Regel employee_tip_payout_method_entry", message = message)
        assertContains(message, "item_transfer: 1 Zeile(n) verletzen die Regel item_transfer_shape_chk", message = message)
        assertContains(message, "changelog_release: 1 Versionsbezeichnung(en) sind länger als 60 Zeichen", message = message)
        assertContains(message, "Bitte den Support kontaktieren", message = message)

        db.connection.use { c ->
            assertEquals(emptyList(), c.list("SELECT version FROM flyway_schema_history WHERE version = '$GUARD_VERSION' AND success"))
            assertEquals(listOf("false"), c.list("SELECT indisunique::TEXT FROM pg_index WHERE indexrelid = 'tse_transaction_one_live_per_vorgang'::regclass"))
            assertEquals(
                listOf("c"),
                c.list(
                    "SELECT confdeltype::TEXT FROM pg_constraint WHERE contype = 'f' AND conrelid = 'zbon_promotion_summary'::regclass",
                ),
                "the V79 CASCADE is still there: nothing was changed",
            )
        }
    }

    @Test
    @DisplayName("V82's non-unique fallbacks over clean data become the fresh install's unique guards")
    fun nonUniqueFallbacksBecomeUnique() {
        val db = installBelowGuard()
        db.connection.use { c ->
            c.exec(
                "DROP INDEX tse_transaction_one_live_per_vorgang",
                "CREATE INDEX tse_transaction_one_live_per_vorgang ON tse_transaction (reference_id, entity_type) " +
                    "WHERE state <> 'SUPERSEDED' AND reference_id IS NOT NULL AND entity_type IS NOT NULL",
                "DROP INDEX idx_tse_tx_serial_hex_tanr",
                "CREATE INDEX idx_tse_tx_serial_hex_tanr ON tse_transaction (tse_serial_hex, transaction_number)",
            )
            insertTse(c, referenceId = 42, serialHex = "AA", tanr = 1)
            insertTse(c, referenceId = 43, serialHex = "AA", tanr = 2)
        }

        assertTrue(flyway(db, target = null).migrate().success)

        db.connection.use { c ->
            assertEquals(listOf("true"), c.list("SELECT indisunique::TEXT FROM pg_index WHERE indexrelid = 'tse_transaction_one_live_per_vorgang'::regclass"))
            assertEquals(
                listOf("u"),
                c.list("SELECT contype::TEXT FROM pg_constraint WHERE conname = 'idx_tse_tx_serial_hex_tanr' AND conrelid = 'tse_transaction'::regclass"),
            )
        }
    }

    @Test
    @DisplayName("the read-only data check reports each planted conflict, and nothing on a clean install")
    fun dataCheckScriptFindsTheConflicts() {
        val conflicting = installBelowGuard()
        conflicting.connection.use { plantConflicts(it) }
        val found = conflicting.connection.use { runDataCheck(it) }.filterValues { it != 0L }
        assertEquals(
            mapOf(
                "tse_live_per_vorgang tse_transaction_one_live_per_vorgang" to 1L,
                "unique_duplicates idx_tse_tx_serial_hex_tanr (tse_serial_hex,transaction_number)" to 1L,
                "foreign_key_orphans fk_zbon_promotion_summary_zbon_id__zbon_id (zbon_id -> zbon.zbon_id)" to 1L,
                "check_violations update_settings_singleton_chk" to 1L,
                "check_violations update_settings_token_pair_chk" to 1L,
                "check_violations issue_report_settings_singleton_chk" to 1L,
                "check_violations issue_report_settings_token_pair_chk" to 1L,
                "check_violations employee_tip_payout_method_entry" to 1L,
                "check_violations item_transfer_shape_chk" to 1L,
                "column_length release_version <= 60" to 1L,
            ),
            found,
        )

        val clean = installBelowGuard()
        assertTrue(flyway(clean, target = null).migrate().success)
        val checks = clean.connection.use { runDataCheck(it) }
        // Every unique rule, the TSE rule, the six CHECKs and the column length; no foreign key is left to re-create.
        assertEquals(58, checks.keys.count { it.startsWith("unique_duplicates ") }, "every unique rule is checked")
        assertEquals(58 + 1 + 6 + 1, checks.size, "after V142 no foreign key differs, so none is orphan-checked: $checks")
        assertEquals(emptyMap(), checks.filterValues { it != 0L })
    }

    @Test
    @DisplayName("the data check script carries exactly V142's rule lists")
    fun dataCheckScriptMatchesTheMigration() {
        val migration = checkNotNull(javaClass.classLoader.getResource("db/migration/$GUARD_FILE")) { "$GUARD_FILE missing" }.readText()
        assertEquals(ruleTuples(migration), ruleTuples(dataCheckScript.readText()))
        assertEquals(58 + 192, ruleTuples(migration).size, "expected 58 unique and 192 foreign-key rules")
    }

    /**
     * The ten conflicts: a doubly signed Vorgang, a doubly encoded TSE serial + TANR, an orphan under a foreign key
     * V142 re-creates, a row against each of the six kept CHECKs (the V87/V95/V82 originals dropped first, so the rows
     * can be written; a second settings row breaks the singleton and, with half a token, the token pair) and a long
     * release version.
     */
    private fun plantConflicts(c: Connection) {
        c.exec(
            "DROP INDEX tse_transaction_one_live_per_vorgang",
            "CREATE INDEX tse_transaction_one_live_per_vorgang ON tse_transaction (reference_id, entity_type) " +
                "WHERE state <> 'SUPERSEDED' AND reference_id IS NOT NULL AND entity_type IS NOT NULL",
            "DROP INDEX idx_tse_tx_serial_hex_tanr",
            "CREATE INDEX idx_tse_tx_serial_hex_tanr ON tse_transaction (tse_serial_hex, transaction_number)",
        )
        insertTse(c, referenceId = 42, serialHex = "AA", tanr = 1)
        insertTse(c, referenceId = 42, serialHex = "BB", tanr = 1)
        insertTse(c, referenceId = 50, serialHex = "CC", tanr = 7)
        insertTse(c, referenceId = 51, serialHex = "CC", tanr = 7)
        insertRow(c, "zbon_promotion_summary", mapOf("zbon_id" to "987654"))
        insertRow(c, "item_transfer", mapOf("order_item_id" to "NULL", "order_item_ids" to "NULL"))
        insertRow(c, "changelog_release", mapOf("release_version" to "'${"9".repeat(61)}'"))
        c.exec(
            "ALTER TABLE update_settings DROP CONSTRAINT update_settings_singleton_chk",
            "ALTER TABLE update_settings DROP CONSTRAINT update_settings_token_pair_chk",
            "ALTER TABLE issue_report_settings DROP CONSTRAINT issue_report_settings_singleton_chk",
            "ALTER TABLE issue_report_settings DROP CONSTRAINT issue_report_settings_token_pair_chk",
            "ALTER TABLE employee_tip_payout DROP CONSTRAINT employee_tip_payout_method_entry",
        )
        insertRow(c, "update_settings", mapOf("id" to "2", "token_ciphertext" to "'x'"))
        insertRow(c, "issue_report_settings", mapOf("id" to "2", "token_ciphertext" to "'x'"))
        insertRow(c, "employee_tip_payout", mapOf("method" to "'CASH'", "kassenbuch_header_id" to "NULL"))
    }

    private fun insertTse(
        c: Connection,
        referenceId: Long,
        serialHex: String,
        tanr: Long,
    ) = insertRow(
        c,
        "tse_transaction",
        mapOf(
            "reference_id" to "$referenceId",
            "entity_type" to "'BILL'",
            "state" to "'FINISHED'",
            "tse_serial_hex" to "'$serialHex'",
            "tse_serial_number" to "'$serialHex-$referenceId'",
            "transaction_number" to "$tanr",
        ),
    )

    /**
     * Inserts one row into [table], foreign keys off for the statement: [values] are SQL literals by column, every other
     * NOT NULL column without a default gets a dummy of its type. Only what the guard reads is under test.
     */
    private fun insertRow(
        c: Connection,
        table: String,
        values: Map<String, String>,
    ) {
        val filled =
            c
                .rows(
                    "SELECT column_name, data_type FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '$table' " +
                        "AND is_nullable = 'NO' AND column_default IS NULL ORDER BY ordinal_position",
                ).filter { (name, _) -> name !in values }
                .associate { (name, type) -> name to dummyOf(type) }
        val all = values + filled
        c.exec(
            "SET session_replication_role = replica",
            "INSERT INTO $table (${all.keys.joinToString { "\"$it\"" }}) VALUES (${all.values.joinToString()})",
            "SET session_replication_role = DEFAULT",
        )
    }

    private fun dummyOf(type: String): String =
        when (type) {
            "text", "character varying", "character" -> "'x'"
            "integer", "bigint", "smallint", "numeric", "real", "double precision" -> "1"
            "boolean" -> "FALSE"
            "uuid" -> "gen_random_uuid()"
            "jsonb", "json" -> "'[]'"
            "date" -> "CURRENT_DATE"
            "time without time zone" -> "CURRENT_TIME"
            "bytea" -> "'\\x00'"
            else -> if (type.startsWith("timestamp")) "CURRENT_TIMESTAMP" else error("no dummy for column type $type")
        }

    /** `check rule` → conflicts, one entry per row of the data check script. */
    private fun runDataCheck(c: Connection): Map<String, Long> =
        c.createStatement().use { st ->
            st.executeQuery(dataCheckScript.readText()).use { rs ->
                buildMap { while (rs.next()) put("${rs.getString("check_name")} ${rs.getString("rule")}", rs.getLong("conflicts")) }
            }
        }

    /** The `('table', 'name', ...)` tuples of a file's VALUES lists for the unique and foreign-key rules. */
    private fun ruleTuples(sql: String): Set<String> =
        Regex("""^\s*\('([a-z0-9_]+)', '([a-z0-9_]+)', '([a-z][a-z0-9_,]*)'(, '[a-z0-9_]+', '[a-z0-9_]+', '[rcn]')?\)""", RegexOption.MULTILINE)
            .findAll(sql)
            .map { it.value.trim() }
            .toSet()

    /** A fresh database upgraded from the v76 base to the version just below V142. */
    private fun installBelowGuard(): DataSource {
        val db = EmbeddedPostgresServer.newDatabase()
        db.connection.use { c ->
            c.autoCommit = true
            c.createStatement().use { it.execute(baseSchemaSql()) }
        }
        val below =
            flyway(db, target = null)
                .info()
                .all()
                .map { it.version }
                .filter { it < GUARD_VERSION }
                .max()
        check(flyway(db, target = below).migrate().success) { "could not reach V${below.version}" }
        return db
    }

    private fun flyway(
        db: DataSource,
        target: MigrationVersion?,
    ): Flyway =
        Flyway
            .configure()
            .dataSource(db)
            .locations("classpath:db/migration")
            .baselineOnMigrate(true)
            .baselineVersion(RestoreStaging.BASE_VERSION.toString())
            .apply { if (target != null) target(target) }
            .load()

    private fun baseSchemaSql(): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream("db/restore-base/base_schema_v76.sql")) { "base_schema_v76.sql missing" }
            .use { it.readBytes().decodeToString() }

    private fun Connection.exec(vararg sql: String) = createStatement().use { st -> sql.forEach { st.execute(it) } }

    private fun Connection.list(sql: String): List<String> = rows(sql).map { it.first }

    private fun Connection.rows(sql: String): List<Pair<String, String>> =
        createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                val two = rs.metaData.columnCount > 1
                buildList { while (rs.next()) add(rs.getString(1) to (if (two) rs.getString(2) else "")) }
            }
        }

    private companion object {
        val GUARD_VERSION: MigrationVersion = MigrationVersion.fromVersion("142")
        const val GUARD_FILE = "V142__align_upgraded_schema_with_fresh_install.sql"
        val dataCheckScript: File
            get() = File(SourceRoots.repoRoot, "docs/superpowers/plans/2026-11-21-database-engine-framework-step5-s5-v142-data-check.sql")
    }
}
