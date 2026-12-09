package org.example.project.ecr.db

import org.example.project.db.DatabaseEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile

/**
 * Runs [ProductCategoryRepositoryContract] on SQLite: a fresh file database per test, opened the way
 * the server opens it (WAL, foreign keys, busy timeout). A file, not `:memory:`, so the concurrency
 * case runs one connection per thread, as production does.
 */
class ProductCategoryRepositorySqliteTest : ProductCategoryRepositoryContract() {
    private lateinit var file: SqliteTestFile

    // The contract's @BeforeEach calls newEngine() first, so the per-test database is created here.
    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        EcrDatabase.Schema.create(engine.driver)
        return engine
    }

    override fun seedActiveProducts(
        categoryId: Int,
        count: Int,
    ) = insertProducts(categoryId, count, active = true)

    override fun seedInactiveProducts(
        categoryId: Int,
        count: Int,
    ) = insertProducts(categoryId, count, active = false)

    override fun afterEngineClosed() = file.close()
}
