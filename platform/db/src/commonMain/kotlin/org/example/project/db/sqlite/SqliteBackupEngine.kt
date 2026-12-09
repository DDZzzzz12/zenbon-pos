package org.example.project.db.sqlite

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import org.example.project.db.DatabaseEngine
import org.example.project.db.EngineKind
import org.example.project.db.archive.ArchiveCatalog
import org.example.project.db.archive.ArchiveColumn
import org.example.project.db.archive.ArchiveIntegrity
import org.example.project.db.archive.ArchiveManifest
import org.example.project.db.archive.ArchiveRefusal
import org.example.project.db.archive.ArchiveSink
import org.example.project.db.archive.ArchiveSource
import org.example.project.db.archive.ArchiveTable
import org.example.project.db.archive.BackupEngine
import org.example.project.db.archive.CanonicalValues
import org.example.project.db.archive.ColumnFamily
import org.example.project.db.archive.CsvReader
import org.example.project.db.archive.CsvWriter
import org.example.project.db.archive.ManifestTally
import org.example.project.db.archive.RestoreSteps
import org.example.project.db.archive.TableManifest

/**
 * The SQLite [BackupEngine] (spec §7). Writes every [catalog] table in primary-key order in the canonical spelling.
 * Restores only an archive with a manifest at [expectedVersion], into a file at that version: one write
 * transaction deletes every row, inserts the archive's in batches, checks every foreign key, re-reads every table
 * and compares it with the manifest, runs the caller's [RestoreSteps] and commits. Any refusal or mismatch rolls
 * everything back. `sqlite_sequence` is emptied first, so SQLite refills it from the inserted maxima, which gives
 * the next id Postgres's `setval` would.
 */
class SqliteBackupEngine(
    private val engine: DatabaseEngine,
    private val catalog: ArchiveCatalog,
    private val expectedVersion: Int,
) : BackupEngine {
    init {
        require(engine.kind == EngineKind.SQLITE) { "SqliteBackupEngine needs a SQLite engine, got ${engine.kind}" }
    }

    private val driver: SqlDriver get() = engine.driver

    override val kind: EngineKind = EngineKind.SQLITE

    override suspend fun productVersion(): String =
        engine.transactor.run {
            "SQLite " + driver.executeQuery(null, "SELECT sqlite_version()", { c -> QueryResult.Value(if (c.next().value) c.getString(0) else null) }, 0).value
        }

    override suspend fun schemaVersion(): Int? = engine.transactor.run { userVersion() }

    override suspend fun hasRows(table: String): Boolean =
        engine.transactor.run {
            table in existingTables() && scalarLong("SELECT EXISTS (SELECT 1 FROM ${quote(table)})") == 1L
        }

    override suspend fun write(sink: ArchiveSink): ArchiveManifest =
        engine.transactor.run {
            ArchiveManifest(schemaVersion = userVersion(), engine = kind.name, tables = writeTables(sink))
        }

    override suspend fun checkRestorable(source: ArchiveSource) {
        requireSameVersionManifest(source)
        engine.transactor.run { requireFileAtExpectedVersion() }
    }

    override suspend fun restore(
        source: ArchiveSource,
        steps: RestoreSteps,
    ) {
        val manifest = requireSameVersionManifest(source)
        val loadable = checkIntegrity(source, manifest)
        engine.transactor.run(write = true) {
            requireFileAtExpectedVersion()
            driver.execute(null, "PRAGMA defer_foreign_keys = ON", 0)
            deleteAll()
            loadable.forEach { table -> insertAll(table, source) }
            requireForeignKeys()
            verifyLoaded(manifest, loadable.map { it.name }.toSet())
            steps.inTransaction(driver, kind)
        }
    }

    // ---- writing --------------------------------------------------------------------------------

    /** Every catalog table this file has, as canonical CSV, tallied as written. */
    private fun writeTables(sink: ArchiveSink): Map<String, TableManifest> {
        val present = existingTables()
        val result = linkedMapOf<String, TableManifest>()
        catalog.tables.values.filter { it.name in present }.sortedBy { it.name }.forEach { table ->
            val tally = ManifestTally(table)
            val header = table.columns.map { it.name }
            sink.table(table.name) { emit ->
                val writer = CsvWriter(emit)
                writer.row(header)
                selectCanonical(table) { row ->
                    writer.row(row)
                    tally.accept(header, row)
                }
            }
            result[table.name] = tally.result()
        }
        return result
    }

    private fun selectCanonical(
        table: ArchiveTable,
        onRow: (List<String?>) -> Unit,
    ) {
        val columns = table.columns.joinToString(", ") { quote(it.name) }
        val order = table.primaryKey.ifEmpty { listOf("rowid") }.joinToString(", ") { if (it == "rowid") it else quote(it) }
        driver.executeQuery(
            null,
            "SELECT $columns FROM ${quote(table.name)} ORDER BY $order",
            { cursor ->
                while (cursor.next().value) onRow(table.columns.mapIndexed { i, col -> readCanonical(cursor, i, col) })
                QueryResult.Unit
            },
            0,
        )
    }

    private fun readCanonical(
        cursor: SqlCursor,
        index: Int,
        column: ArchiveColumn,
    ): String? =
        when (column.family) {
            ColumnFamily.BOOLEAN -> cursor.getLong(index)?.let { if (it != 0L) "true" else "false" }
            ColumnFamily.INTEGER -> cursor.getLong(index)?.toString()
            ColumnFamily.REAL -> cursor.getDouble(index)?.let(CanonicalValues::real)
            ColumnFamily.BINARY -> cursor.getBytes(index)?.let(::hex)
            else -> CanonicalValues.canonical(column.family, column.scale, cursor.getString(index))
        }

    // ---- restoring ------------------------------------------------------------------------------

    /**
     * Before anything is touched: every CSV agrees with its manifest entry, every table the file has is in the
     * archive, and a table this installation does not know is accepted only when it is empty. Returns the tables to
     * load.
     */
    private suspend fun checkIntegrity(
        source: ArchiveSource,
        manifest: ArchiveManifest,
    ): List<ArchiveTable> {
        ArchiveIntegrity.verify(source, manifest)
        val present = engine.transactor.run { existingTables() }
        val known = catalog.tables.values.filter { it.name in present }
        (known.map { it.name } - source.tables).firstOrNull()?.let { throw ArchiveRefusal.Damaged(it, "is missing from the backup") }
        source.tables.filter { name -> known.none { it.name == name } }.forEach { name ->
            if (manifest.tables.getValue(name).rows > 0) throw ArchiveRefusal.Damaged(name, "is not a table of this installation")
        }
        return known.sortedBy { it.name }
    }

    /** Empties every table, children before parents so no `ON DELETE RESTRICT` fires, then `sqlite_sequence`. */
    private fun deleteAll() {
        val tables = existingTables()
        val parents = mutableMapOf<String, MutableSet<String>>()
        tables.forEach { child ->
            foreignKeys(child).forEach { fk ->
                if (fk.parent == child) {
                    if (fk.onDelete ==
                        "RESTRICT"
                    ) {
                        driver.execute(null, "UPDATE ${quote(child)} SET ${quote(fk.column)} = NULL WHERE ${quote(fk.column)} IS NOT NULL", 0)
                    }
                } else {
                    parents.getOrPut(child) { mutableSetOf() } += fk.parent
                }
            }
        }
        deletionOrder(tables, parents).forEach { driver.execute(null, "DELETE FROM ${quote(it)}", 0) }
        if ("sqlite_sequence" in allTableNames()) driver.execute(null, "DELETE FROM sqlite_sequence", 0)
    }

    /** Children first: a table is deleted once no table still holding rows references it. A cycle falls back to name order. */
    private fun deletionOrder(
        tables: Set<String>,
        parentsOf: Map<String, Set<String>>,
    ): List<String> {
        val remaining = tables.sorted().toMutableList()
        val order = mutableListOf<String>()
        while (remaining.isNotEmpty()) {
            val leaf =
                remaining.firstOrNull { candidate -> remaining.none { other -> other != candidate && candidate in parentsOf[other].orEmpty() } }
                    ?: remaining.first()
            order += leaf
            remaining -= leaf
        }
        return order
    }

    private fun insertAll(
        table: ArchiveTable,
        source: ArchiveSource,
    ) {
        val reader = CsvReader(source.read(table.name))
        if (!reader.hasNext()) return
        val header = reader.next().map { requireNotNull(it) { "${table.name}: empty column name in the header" } }
        val columns = header.map { name -> table.column(name) ?: throw ArchiveRefusal.Damaged(table.name, "has column $name this installation does not have") }
        val rowsPerStatement = maxOf(1, MAX_PARAMETERS / columns.size)
        val batch = ArrayList<List<String?>>(rowsPerStatement)
        reader.forEach { row ->
            require(row.size == columns.size) { "${table.name}: a row has ${row.size} fields, the header ${columns.size}" }
            batch += row
            if (batch.size == rowsPerStatement) {
                insertBatch(table.name, columns, batch)
                batch.clear()
            }
        }
        if (batch.isNotEmpty()) insertBatch(table.name, columns, batch)
    }

    private fun insertBatch(
        table: String,
        columns: List<ArchiveColumn>,
        rows: List<List<String?>>,
    ) {
        val tuple = columns.joinToString(", ", "(", ")") { "?" }
        val sql = "INSERT INTO ${quote(table)} (${columns.joinToString(", ") { quote(it.name) }}) VALUES " + rows.joinToString(", ") { tuple }
        driver.execute(null, sql, columns.size * rows.size) {
            var i = 0
            rows.forEach { row -> row.forEachIndexed { c, raw -> bind(i++, columns[c], raw) } }
        }
    }

    private fun SqlPreparedStatement.bind(
        index: Int,
        column: ArchiveColumn,
        raw: String?,
    ) {
        val value = CanonicalValues.canonical(column.family, column.scale, raw)
        when (column.family) {
            ColumnFamily.BOOLEAN -> bindLong(index, value?.let { if (it == "true") 1L else 0L })
            ColumnFamily.INTEGER -> bindLong(index, value?.toLong())
            ColumnFamily.REAL -> bindDouble(index, value?.toDouble())
            ColumnFamily.BINARY -> bindBytes(index, value?.let(::unhex))
            else -> bindString(index, value)
        }
    }

    private fun requireForeignKeys() {
        val violations = linkedMapOf<String, Long>()
        driver.executeQuery(
            null,
            "SELECT \"table\", parent FROM pragma_foreign_key_check",
            { c ->
                while (c.next().value) {
                    val key = "${c.getString(0)} -> ${c.getString(1)}"
                    violations[key] = (violations[key] ?: 0L) + 1
                }
                QueryResult.Unit
            },
            0,
        )
        if (violations.isNotEmpty()) {
            throw IllegalStateException(
                "Restore aborted: the restored data violates " + violations.entries.joinToString("; ") { "${it.key}: ${it.value} orphaned row(s)" } +
                    ". The restored data was rolled back and the database still holds its previous rows.",
            )
        }
    }

    private fun verifyLoaded(
        manifest: ArchiveManifest,
        loaded: Set<String>,
    ) {
        val actual = writeTables { _, write -> write { } }
        loaded.forEach { name ->
            val expected = manifest.tables.getValue(name)
            val got = actual.getValue(name)
            if (got != expected) throw ArchiveRefusal.LoadMismatch(name, expected, got)
        }
    }

    // ---- catalog lookups ------------------------------------------------------------------------

    /** The archive's manifest, refused when there is none or it names another schema version. */
    private fun requireSameVersionManifest(source: ArchiveSource): ArchiveManifest {
        val manifest = source.manifest ?: throw ArchiveRefusal.NoManifest()
        if (manifest.schemaVersion != expectedVersion) throw versionRefusal(manifest.schemaVersion)
        return manifest
    }

    private fun requireFileAtExpectedVersion() {
        val fileVersion = userVersion()
        if (fileVersion != expectedVersion) {
            throw ArchiveRefusal.SchemaVersionMismatch(fileVersion, expectedVersion, "this SQLite file is not at this build's version")
        }
    }

    private fun versionRefusal(archive: Int?): ArchiveRefusal =
        ArchiveRefusal.SchemaVersionMismatch(archive, expectedVersion, "on SQLite only backups of the same version can be restored")

    private fun userVersion(): Int = scalarLong("PRAGMA user_version").toInt()

    private fun allTableNames(): Set<String> =
        buildSet {
            driver.executeQuery(
                null,
                "SELECT name FROM sqlite_master WHERE type = 'table'",
                { c ->
                    while (c.next().value) add(c.getString(0)!!)
                    QueryResult.Unit
                },
                0,
            )
        }

    /** The file's data tables: every table but SQLite's own. */
    private fun existingTables(): Set<String> = allTableNames().filter { !it.startsWith("sqlite_") }.sorted().toSet()

    private fun foreignKeys(table: String): List<ForeignKey> =
        buildList {
            driver.executeQuery(
                null,
                "SELECT \"table\", \"from\", on_delete FROM pragma_foreign_key_list(?)",
                { c ->
                    while (c.next().value) add(ForeignKey(c.getString(0)!!, c.getString(1)!!, c.getString(2)!!))
                    QueryResult.Unit
                },
                1,
            ) { bindString(0, table) }
        }

    private fun scalarLong(sql: String): Long =
        driver.executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0) ?: 0L else 0L) }, 0).value

    private data class ForeignKey(
        val parent: String,
        val column: String,
        val onDelete: String,
    )

    private companion object {
        /** Bound parameters per INSERT; SQLite's limit is 32 766. */
        const val MAX_PARAMETERS = 30_000

        fun quote(identifier: String): String = "\"" + identifier.replace("\"", "\"\"") + "\""

        fun hex(bytes: ByteArray): String = "\\x" + bytes.joinToString("") { b -> (b.toInt() and 0xff).toString(16).padStart(2, '0') }

        fun unhex(text: String): ByteArray =
            text
                .substring(2)
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
    }
}
