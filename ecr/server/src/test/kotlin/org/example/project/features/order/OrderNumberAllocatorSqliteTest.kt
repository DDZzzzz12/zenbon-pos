package org.example.project.features.order

import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines
import org.example.project.db.testing.SqliteTestFile

/**
 * Runs [OrderNumberAllocatorContract] on SQLite: a fresh file database per test, opened as the server opens it. Write
 * transactions serialise here, so the concurrency cases show the serialised result and exercise no lock.
 */
class OrderNumberAllocatorSqliteTest : OrderNumberAllocatorContract() {
    private lateinit var file: SqliteTestFile

    override val writersOverlap = false

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        return EcrTestEngines.sqlite(file)
    }

    override fun afterEngineClosed() = file.close()
}
