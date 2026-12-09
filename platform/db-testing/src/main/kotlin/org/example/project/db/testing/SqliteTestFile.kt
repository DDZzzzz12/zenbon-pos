package org.example.project.db.testing

import java.nio.file.Files
import java.nio.file.Path

/** A SQLite database file in a private temp directory, deleted on close. */
class SqliteTestFile : AutoCloseable {
    private val dir: Path = Files.createTempDirectory("sqlite-test")
    val path: String = dir.resolve("test.db").toString()

    override fun close() {
        dir.toFile().deleteRecursively()
    }
}
