package org.example.project.features.product

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines
import org.example.project.db.testing.SqliteTestFile

/** Runs [ProductExtrasRepositoryContract] on SQLite: a fresh file database per test, opened as the server opens it. */
class ProductExtrasRepositorySqliteTest : ProductExtrasRepositoryContract() {
    private lateinit var file: SqliteTestFile

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        return EcrTestEngines.sqlite(file)
    }

    override fun afterEngineClosed() = file.close()
}
