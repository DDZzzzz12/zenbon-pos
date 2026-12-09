package org.example.project.ecr.db

import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.ScratchDdl
import java.io.File

/**
 * Runs [ProductCategoryRepositoryContract] on PostgreSQL: a fresh embedded database per test, with the
 * production-shaped schema from the check module's `EcrSchema.sq` (the same queries, the SQLite-
 * generated code, a different engine).
 */
class ProductCategoryRepositoryPostgresTest : ProductCategoryRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        dataSource.connection.use { it.createStatement().execute(ScratchDdl.fromSq(POSTGRES_SCHEMA)) }
        return PostgresEngine(dataSource)
    }

    override fun seedActiveProducts(
        categoryId: Int,
        count: Int,
    ) = insertProducts(categoryId, count, active = true)

    override fun seedInactiveProducts(
        categoryId: Int,
        count: Int,
    ) = insertProducts(categoryId, count, active = false)

    private companion object {
        /** Absolute path, set by the `ecr.pgSchema` system property of this module's test task. */
        val POSTGRES_SCHEMA = File(requireNotNull(System.getProperty("ecr.pgSchema")) { "system property ecr.pgSchema is not set" })
    }
}
