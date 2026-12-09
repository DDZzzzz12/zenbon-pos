package org.example.project.features.customexport

import org.example.project.db.DatabaseEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.features.customexport.domain.catalogue.ExportTableRegistry

/**
 * Runs [ExportResidualParityContract] on SQLite: a fresh file database per test with the [SqliteMirrorDdl] of
 * the production Postgres shapes of the three tables the comparison reads (as [ExportRunnerSqliteTest] does).
 */
class ExportResidualParitySqliteTest : ExportResidualParityContract() {
    private lateinit var file: SqliteTestFile

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        val primaryKeys = ExportTableRegistry.entries.associate { it.table to it.idColumn }
        SqliteMirrorDdl
            .statements(ExportRunnerContract.productionTables.filter { it.name in TABLES }, primaryKeys)
            .forEach { engine.driver.execute(null, it, 0) }
        return engine
    }

    override fun afterEngineClosed() = file.close()

    private companion object {
        val TABLES = setOf("invoice", "invoice_booking", "sales_invoice")
    }
}
