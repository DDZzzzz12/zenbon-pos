package org.example.project.features.monthlyclose

import org.example.project.db.DatabaseEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.fiscal.db.FiscalDatabase

/** Runs [SimulatedSignatureRepositoryContract] on SQLite: a fresh file database per test, opened as the server opens it. */
class SimulatedSignatureRepositorySqliteTest : SimulatedSignatureRepositoryContract() {
    private lateinit var file: SqliteTestFile

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        FiscalDatabase.Schema.create(engine.driver)
        return engine
    }

    override fun afterEngineClosed() = file.close()
}
