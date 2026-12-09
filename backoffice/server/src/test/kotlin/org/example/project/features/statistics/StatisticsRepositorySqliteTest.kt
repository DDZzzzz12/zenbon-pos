package org.example.project.features.statistics

import org.example.project.db.DatabaseEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.ecr.db.EcrDatabase

/** Runs [StatisticsRepositoryContract] on SQLite: a fresh file database per test with `EcrDatabase.Schema`. */
class StatisticsRepositorySqliteTest : StatisticsRepositoryContract() {
    private lateinit var file: SqliteTestFile

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        EcrDatabase.Schema.create(engine.driver)
        return engine
    }

    override fun afterEngineClosed() = file.close()
}
