package org.example.project.testutils

import org.example.project.db.DatabaseEngine
import javax.sql.DataSource

/**
 * One test's own database, on whichever engine the run selected ([TestEngines]): the engine every repository and
 * transactor of the test runs on, and a data source for raw JDBC reads ([org.example.project.testutils.seed.TestSql]).
 * Implemented by [TestDbHandle] (embedded Postgres) and [SqliteTestDbHandle] (an installation SQLite file).
 */
interface TestDatabase : AutoCloseable {
    val engine: DatabaseEngine
    val dataSource: DataSource

    override fun close()
}
