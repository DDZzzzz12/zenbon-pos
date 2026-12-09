package org.example.project.features.salesinvoice

import org.example.project.accounting.db.AccountingDatabase
import org.example.project.db.DatabaseEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile

/** Runs [ArNumberSequenceConcurrencyContract] on SQLite, where the writer serialises the issuances. */
class ArNumberSequenceConcurrencySqliteTest : ArNumberSequenceConcurrencyContract() {
    private lateinit var file: SqliteTestFile

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        AccountingDatabase.Schema.create(engine.driver)
        return engine
    }

    override fun afterEngineClosed() = file.close()
}
