package org.example.project.features.backup.data.service

import org.example.project.database.DatabaseSchemaVersion
import org.example.project.database.LiveDataSourceProvider
import org.example.project.db.EngineKind
import org.example.project.db.archive.ArchiveIntegrity
import org.example.project.db.archive.ArchiveManifest
import org.example.project.db.archive.ArchiveRefusal
import org.example.project.db.archive.ArchiveSink
import org.example.project.db.archive.ArchiveSource
import org.example.project.db.archive.BackupEngine
import org.example.project.db.archive.ManifestTally
import org.example.project.db.archive.RestoreSteps
import org.example.project.db.archive.TableManifest
import org.example.project.utils.quoteSqlIdentifier
import org.postgresql.copy.CopyManager
import org.postgresql.core.BaseConnection
import org.slf4j.LoggerFactory
import java.io.StringWriter
import java.sql.Connection

/**
 * The Postgres [BackupEngine] (spec §7). Writes every table with `COPY (SELECT …)` in the canonical spelling
 * ([PostgresCanonicalSelect]) from one REPEATABLE READ snapshot, tallied into the manifest.
 *
 * Restores every archive a build before step 3 restored, the same way ([ArchiveTables], [RestoreStaging] for
 * v1.0.x, [RestoreRepairs], [ForeignKeyIntegrityCheck]), plus three rules:
 * - an archive newer than [currentVersion] is refused before anything is touched;
 * - an archive with a manifest is checked against it before anything is touched ([ArchiveIntegrity]);
 * - a same-version archive with a manifest is re-read after loading and before the repairs, and a count or total
 *   that differs rolls the whole restore back. An older archive is not, because its migrations and repairs
 *   legitimately change rows.
 */
class PostgresBackupEngine(
    private val liveDataSource: LiveDataSourceProvider,
    private val currentVersion: Int = DatabaseSchemaVersion.CURRENT,
) : BackupEngine {
    private val logger = LoggerFactory.getLogger(PostgresBackupEngine::class.java)

    override val kind: EngineKind = EngineKind.POSTGRES

    override suspend fun productVersion(): String = liveDataSource.liveDataSource().connection.use { "PostgreSQL " + it.metaData.databaseProductVersion }

    override suspend fun schemaVersion(): Int? = liveDataSource.liveDataSource().connection.use { flywayVersion(it) }

    /**
     * The table name is used unquoted, on purpose: a constant lowercase name resolves on Postgres (folds to lower).
     */
    override suspend fun hasRows(table: String): Boolean {
        require(SIMPLE_NAME.matches(table)) { "hasRows takes a plain lowercase table name, got '$table'" }
        return liveDataSource.liveDataSource().connection.use { conn ->
            conn.createStatement().use { st -> st.executeQuery("SELECT 1 FROM $table LIMIT 1").use { it.next() } }
        }
    }

    override suspend fun write(sink: ArchiveSink): ArchiveManifest =
        liveDataSource.liveDataSource().connection.use { conn ->
            val autoCommit = conn.autoCommit
            conn.autoCommit = false
            conn.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            try {
                val version = flywayVersion(conn)
                val tables = writeTables(conn, sink)
                conn.commit()
                ArchiveManifest(schemaVersion = version ?: UNKNOWN_VERSION, engine = kind.name, tables = tables)
            } catch (e: Exception) {
                conn.rollback()
                throw e
            } finally {
                conn.autoCommit = autoCommit
            }
        }

    override suspend fun checkRestorable(source: ArchiveSource) = refuseNewer(source.schemaVersion)

    override suspend fun restore(
        source: ArchiveSource,
        steps: RestoreSteps,
    ) {
        val version = source.schemaVersion
        refuseNewer(version)
        val manifest = source.manifest
        manifest?.let { ArchiveIntegrity.verify(source, it) }
        val csv = source.tables.associateWith { table -> readAll(source.read(table)).toByteArray() }
        val archiveTables = upgradeIfOlder(version, csv)
        val verifyAgainst = manifest?.takeIf { version == currentVersion }
        // A staged archive ran the whole migration chain; only a direct load skipped migrations the repairs must replay.
        val skippedFrom = version?.takeUnless { RestoreStaging.isNeeded(it.toString()) }
        liveDataSource.liveDataSource().connection.use { conn -> load(conn, archiveTables, skippedFrom, verifyAgainst, steps) }
    }

    /** An archive newer than this installation is refused; an older one is migrated, an unknown one loaded as is. */
    private fun refuseNewer(version: Int?) {
        if (version != null && version > currentVersion) {
            throw ArchiveRefusal.SchemaVersionMismatch(
                version,
                currentVersion,
                "the backup is from a newer program version: update the program first; nothing was restored",
            )
        }
    }

    // ---- writing --------------------------------------------------------------------------------

    private fun writeTables(
        conn: Connection,
        sink: ArchiveSink,
    ): Map<String, TableManifest> {
        val shapes = PostgresArchiveShape.catalog(conn)
        val result = linkedMapOf<String, TableManifest>()
        ArchiveTables.discover(conn).forEach { table ->
            val text = copyCanonical(conn, table)
            result[table] = ManifestTally.of(requireNotNull(shapes.table(table)) { "no shape for $table" }, text.iterator())
            sink.table(table) { emit -> emit(text) }
        }
        logger.info("write: archived {} tables", result.size)
        return result
    }

    private fun copyCanonical(
        conn: Connection,
        table: String,
    ): String =
        StringWriter()
            .also { out -> CopyManager(conn.unwrap(BaseConnection::class.java)).copyOut(PostgresCanonicalSelect.copyOut(conn, table), out) }
            .toString()

    // ---- restoring ------------------------------------------------------------------------------

    /**
     * The restore transaction, as before step 3: triggers off and every table emptied (including those the archive
     * cannot replace; [RestoreRepairs] relies on it), the load, sequences, then the manifest check for a
     * same-version archive, the repairs, the foreign-key check and the caller's steps. Any failure rolls back and
     * realigns the sequences with the rows that survived.
     */
    private fun load(
        conn: Connection,
        archiveTables: Map<String, ByteArray>,
        archiveVersion: Int?,
        manifest: ArchiveManifest?,
        steps: RestoreSteps,
    ) {
        val copyManager = CopyManager(conn.unwrap(BaseConnection::class.java))
        val originalAutoCommit = conn.autoCommit
        conn.autoCommit = false
        try {
            conn.createStatement().use { stmt ->
                val existingTables = ArchiveTables.discover(conn)
                val tablesToRestore = archiveTables.keys.filter { it in existingTables }
                logger.info("restore: restoring tablesToRestore={} (of {} in backup)", tablesToRestore.size, archiveTables.size)
                existingTables.forEach { stmt.execute("ALTER TABLE ${quoteSqlIdentifier(it)} DISABLE TRIGGER ALL") }
                if (existingTables.isNotEmpty()) {
                    stmt.execute("TRUNCATE ${existingTables.joinToString(", ") { quoteSqlIdentifier(it) }} RESTART IDENTITY CASCADE")
                }
                tablesToRestore.forEach { table -> ArchiveTables.load(conn, copyManager, table, archiveTables.getValue(table)) }
                ArchiveTables.resetSequences(conn)

                // Before the repairs: a same-version archive needs none, and they must not mask a short load.
                manifest?.let { verifyLoaded(conn, it) }

                RestoreRepairs.apply(conn, archiveVersion)
                requireForeignKeys(conn)
                steps.inTransaction(ConnectionDriver(conn), kind)

                existingTables.forEach { stmt.execute("ALTER TABLE ${quoteSqlIdentifier(it)} ENABLE TRIGGER ALL") }
            }
            conn.commit()
            logger.info("restore: committed")
        } catch (e: Exception) {
            conn.rollback()
            logger.error("restore: failed, rolled back", e)
            realignSequencesAfterRollback(conn, e)
            throw e
        } finally {
            conn.autoCommit = originalAutoCommit
        }
    }

    private fun verifyLoaded(
        conn: Connection,
        manifest: ArchiveManifest,
    ) {
        val live = ArchiveTables.discover(conn).toSet()
        manifest.tables.entries.sortedBy { it.key }.forEach { (table, expected) ->
            val actual =
                if (table in live) {
                    ManifestTally.of(ArchiveIntegrity.shapeOf(table, expected), copyCanonical(conn, table).iterator())
                } else {
                    TableManifest(0, emptyMap())
                }
            if (actual != expected) throw ArchiveRefusal.LoadMismatch(table, expected, actual)
        }
    }

    private fun requireForeignKeys(conn: Connection) {
        val violations = ForeignKeyIntegrityCheck.findViolations(conn)
        if (violations.isEmpty()) return
        val detail =
            violations.joinToString("; ") {
                "${it.constraint} (${it.childTable}.${it.childColumns.joinToString(",")}): ${it.orphanCount} orphaned row(s)"
            }
        // The load runs with triggers disabled, so nothing else would catch this: a failed restore surfaces now,
        // corruption would surface during a Kassenprüfung.
        throw IllegalStateException(
            "Restore aborted: the restored data violates $detail. The restored data was rolled back and the database " +
                "still holds its previous rows; sequences were realigned with them.",
        )
    }

    /**
     * An archive older than this version's migrations ([RestoreStaging.isNeeded]) is first brought up to date in a
     * staging database, as an in-place upgrade would; a current one loads as is. Runs before the live database is
     * touched.
     */
    private fun upgradeIfOlder(
        version: Int?,
        csvByTable: Map<String, ByteArray>,
    ): Map<String, ByteArray> {
        if (!RestoreStaging.isNeeded(version?.toString())) return csvByTable
        logger.info("restore: archive is at Flyway V{}, migrating it before the load", version)
        return try {
            RestoreStaging.migrate(liveDataSource.liveDataSource(), csvByTable)
        } catch (e: Exception) {
            throw StagingFailed(version, e)
        }
    }

    /**
     * `setval` is not transactional, so a rolled-back restore can leave sequences at the archive's maximum; this
     * puts them back in line with the rows that survived. A failure here is attached to [original].
     */
    private fun realignSequencesAfterRollback(
        conn: Connection,
        original: Exception,
    ) {
        try {
            ArchiveTables.resetSequences(conn)
            conn.commit()
        } catch (e: Exception) {
            logger.error("restore: failed to realign sequences after rollback", e)
            original.addSuppressed(e)
        }
    }

    private fun flywayVersion(conn: Connection): Int? =
        try {
            conn.createStatement().use { st ->
                st
                    .executeQuery("SELECT version FROM flyway_schema_history WHERE success = true ORDER BY installed_rank DESC LIMIT 1")
                    .use { rs -> if (rs.next()) rs.getString(1)?.substringBefore('.')?.toIntOrNull() else null }
            }
        } catch (e: Exception) {
            logger.warn("flywayVersion: could not read the Flyway version", e)
            if (!conn.autoCommit) conn.rollback()
            null
        }

    private fun readAll(chars: CharIterator): String = buildString { chars.forEach { append(it) } }

    /** The staging migration refused the archive; the live database is untouched. */
    class StagingFailed(
        val version: Int?,
        cause: Exception,
    ) : Exception("the backup (database version $version) could not be upgraded to this version", cause)

    companion object {
        /** The manifest's schema version when the source database's own could not be read. Never restorable on SQLite. */
        const val UNKNOWN_VERSION = 0

        private val SIMPLE_NAME = Regex("[a-z_][a-z0-9_]*")
    }
}
