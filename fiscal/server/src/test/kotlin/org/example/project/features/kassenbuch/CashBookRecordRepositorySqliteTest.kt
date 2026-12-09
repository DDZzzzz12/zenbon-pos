package org.example.project.features.kassenbuch

import org.example.project.db.DatabaseEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.fiscal.db.FiscalDatabase

/** Runs [CashBookRecordRepositoryContract] on SQLite: a fresh file database per test, opened as the server opens it. */
class CashBookRecordRepositorySqliteTest : CashBookRecordRepositoryContract() {
    override val oneFiscalIndexViolation = "UNIQUE constraint failed: cash_book.shop_id"

    private lateinit var file: SqliteTestFile

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        FiscalDatabase.Schema.create(engine.driver)
        return engine
    }

    override fun afterEngineClosed() = file.close()
}
