package org.example.project.features.timetracking

import org.example.project.backoffice.db.BackofficeDatabase
import org.example.project.db.DatabaseEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile

/** Runs [TimeApprovalRepositoryContract] on SQLite: a fresh file database per test, opened as the server opens it. */
class TimeApprovalRepositorySqliteTest : TimeApprovalRepositoryContract() {
    private lateinit var file: SqliteTestFile

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        BackofficeDatabase.Schema.create(engine.driver)
        return engine
    }

    override fun afterEngineClosed() = file.close()
}
