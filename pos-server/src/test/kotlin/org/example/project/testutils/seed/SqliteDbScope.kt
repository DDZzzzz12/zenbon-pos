package org.example.project.testutils.seed

import org.example.project.db.DatabaseEngine
import org.example.project.testutils.SqliteTestDbHandle

/**
 * The SQLite twin of [TestDbScope] for tests that need only the engine, fixtures ([seed]) and reads ([sql]): a fresh
 * installation file with the boot defaults seeded. [close] closes the fixtures' Koin, then the file's engine.
 */
class SqliteDbScope private constructor(
    private val db: SqliteTestDbHandle,
) : AutoCloseable {
    val engine: DatabaseEngine get() = db.engine
    val seed: TestSeed = TestSeed(db.engine)
    val sql: TestSql = TestSql(db.dataSource)

    override fun close() {
        try {
            seed.close()
        } finally {
            db.close()
        }
    }

    companion object {
        fun open(): SqliteDbScope {
            val scope = SqliteDbScope(SqliteTestDbHandle.open())
            try {
                BootDefaults.seed(scope.engine)
            } catch (e: Throwable) {
                scope.close()
                throw e
            }
            return scope
        }
    }
}
