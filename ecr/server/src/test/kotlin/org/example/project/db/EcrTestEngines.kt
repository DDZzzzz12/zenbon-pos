package org.example.project.db

import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.ScratchDdl
import org.example.project.db.testing.SqliteTestFile
import org.example.project.ecr.db.EcrDatabase
import java.io.File

/** Fresh engines with the ecr schema, one per contract test: the two legs every ecr repository contract runs on. */
object EcrTestEngines {
    /** SQLite on [file], opened as the server opens it (WAL, foreign keys, busy timeout), with `EcrDatabase.Schema`. */
    fun sqlite(file: SqliteTestFile): DatabaseEngine {
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        EcrDatabase.Schema.create(engine.driver)
        return engine
    }

    /**
     * A fresh embedded Postgres database with the production-shaped check schema (`ecr.pgSchema`), plus the
     * one production foreign key the check schema cannot declare: `r_table.current_table_session_id`, the
     * cycle into `table_session` (the check schema allows no `ALTER TABLE`).
     */
    fun postgres(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(ScratchDdl.fromSq(pgSchema()))
                statement.execute(CURRENT_SESSION_FK)
            }
        }
        return PostgresEngine(dataSource)
    }

    private const val CURRENT_SESSION_FK =
        "ALTER TABLE r_table ADD CONSTRAINT fk_r_table_current_table_session_id__table_session_id " +
            "FOREIGN KEY (current_table_session_id) REFERENCES table_session(table_session_id)"

    /** Absolute path, set by the `ecr.pgSchema` system property of this module's test task. */
    fun pgSchema(): File = File(requireNotNull(System.getProperty("ecr.pgSchema")) { "system property ecr.pgSchema is not set" })
}
