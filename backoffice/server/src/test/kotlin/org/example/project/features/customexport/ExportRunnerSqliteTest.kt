package org.example.project.features.customexport

import org.example.project.backoffice.db.BackofficeDatabase
import org.example.project.db.DatabaseEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.features.customexport.domain.catalogue.ExportTableRegistry

/**
 * Runs [ExportRunnerContract] on SQLite: a fresh file database per test, opened as the server opens it,
 * with the backoffice schema (definitions) and — for the tables the export reads, which other areas own
 * and which have no SQLite schema yet — the [SqliteMirrorDdl] of the production Postgres schema
 * (Decision 10).
 */
class ExportRunnerSqliteTest : ExportRunnerContract() {
    private lateinit var file: SqliteTestFile

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        BackofficeDatabase.Schema.create(engine.driver)
        // The backoffice schema's `employees` is a key-only stub; the staff subject reads the real columns,
        // so the mirror replaces it (with the same `employee_id` primary key the stub's referrers name).
        engine.driver.execute(null, "DROP TABLE employees", 0)
        val primaryKeys = ExportTableRegistry.entries.associate { it.table to it.idColumn }
        SqliteMirrorDdl
            .statements(productionTables.filter { it.name in fixtureTables }, primaryKeys)
            .forEach { engine.driver.execute(null, it, 0) }
        // The definitions' `shop_id` references the stub `shop_info`, and SQLite enforces it.
        engine.driver.execute(null, "INSERT INTO shop_info (shop_id) VALUES (${ExportFixtures.SHOP})", 0)
        return engine
    }

    override fun afterEngineClosed() = file.close()
}
