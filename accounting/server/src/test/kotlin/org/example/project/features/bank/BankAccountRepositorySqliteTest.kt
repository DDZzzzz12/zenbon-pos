package org.example.project.features.bank

import org.example.project.accounting.db.AccountingDatabase
import org.example.project.db.DatabaseEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile

/** Runs [BankAccountRepositoryContract] on SQLite: a fresh file database per test, opened as the server opens it. */
class BankAccountRepositorySqliteTest : BankAccountRepositoryContract() {
    private lateinit var file: SqliteTestFile

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        AccountingDatabase.Schema.create(engine.driver)
        return engine
    }

    override fun afterEngineClosed() = file.close()
}
