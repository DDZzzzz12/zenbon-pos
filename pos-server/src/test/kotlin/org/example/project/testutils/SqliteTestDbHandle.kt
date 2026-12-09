package org.example.project.testutils

import org.example.project.database.InstallationSqliteSchema
import org.example.project.db.DatabaseEngine
import org.example.project.db.testing.SqliteTestFile
import javax.sql.DataSource

/**
 * The SQLite twin of [TestDbHandle]: a private temp file holding a fresh installation schema
 * ([InstallationSqliteSchema.open]) and a [org.example.project.db.sqlite.SqliteEngine] on it. [dataSource] opens plain
 * JDBC connections to the same file with the engine's pragmas. [close] closes the engine, then deletes the file.
 */
class SqliteTestDbHandle private constructor(
    private val file: SqliteTestFile,
    override val engine: DatabaseEngine,
) : TestDatabase {
    override val dataSource: DataSource = SqliteFileDataSource(file.path)

    override fun close() {
        try {
            runCatching { engine.close() }
        } finally {
            file.close()
        }
    }

    companion object {
        /** A new installation database in its own temp file. */
        fun open(): SqliteTestDbHandle {
            val file = SqliteTestFile()
            try {
                return SqliteTestDbHandle(file, InstallationSqliteSchema.open(file.path))
            } catch (e: Exception) {
                file.close()
                throw e
            }
        }
    }
}
