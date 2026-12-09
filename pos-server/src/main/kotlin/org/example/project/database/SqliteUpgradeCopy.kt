package org.example.project.database

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.sql.Connection
import java.sql.DriverManager

/**
 * The copy of a SQLite file made before an upgrade, `<file>.pre-v{from}`. Only the latest copy per from-version is
 * kept (an older one of the same name is replaced); the server never deletes it.
 *
 * The copy is written to `<copy>.tmp`, fsynced, opened read-only and verified (`user_version` equals the source's and
 * `quick_check` is `ok`) and only then moved into place; a copy that fails verification is deleted and the call fails.
 */
object SqliteUpgradeCopy {
    /** Copies the file at [path] (at schema version [from]) and returns the copy. Made before any writable open. */
    fun make(
        path: String,
        from: Int,
    ): File {
        val source = File(path).absoluteFile
        val target = File(source.path + ".pre-v$from")
        val partial = File(target.path + ".tmp")
        try {
            // Created empty and owner-only first: VACUUM INTO accepts an existing empty file, and the copy of a shop's
            // database is never written to a world-readable file.
            OwnerOnlyFile.createEmpty(partial)
            try {
                vacuumInto(source, partial)
            } catch (e: Exception) {
                OwnerOnlyFile.createEmpty(partial)
                checkpointAndCopy(source, partial)
            }
            OwnerOnlyFile.restrict(partial)
            fsync(partial)
            verify(partial, from)
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            fsyncDirectory(target.parentFile)
        } catch (e: Exception) {
            partial.delete()
            throw e
        }
        OwnerOnlyFile.restrict(target)
        return target
    }

    private fun vacuumInto(
        source: File,
        target: File,
    ) {
        DriverManager.getConnection(SqliteReadOnlyUri.of(source)).use { connection ->
            connection.createStatement().use { it.execute("VACUUM INTO '${target.path.replace("'", "''")}'") }
        }
    }

    private fun checkpointAndCopy(
        source: File,
        target: File,
    ) {
        DriverManager.getConnection("jdbc:sqlite:${source.path}").use { connection ->
            connection.createStatement().use { statement ->
                // Columns: busy, log, checkpointed. busy = 1 means the checkpoint did not complete: the main file is stale.
                statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").use {
                    check(it.next() && it.getInt(1) == 0) { "the write-ahead log could not be checkpointed (the database is busy)" }
                }
            }
        }
        // Into the existing owner-only file (the stream truncates it and keeps its permissions).
        source.inputStream().use { input -> target.outputStream().use { input.copyTo(it) } }
    }

    private fun fsync(file: File) {
        FileChannel.open(file.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
    }

    /** Best effort: a directory cannot be opened for fsync on every platform. */
    private fun fsyncDirectory(directory: File) {
        runCatching { FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) } }
    }

    private fun verify(
        copy: File,
        expectedVersion: Int,
    ) {
        // immutable: no -wal/-shm handling for a copy nobody else touches.
        DriverManager.getConnection(SqliteReadOnlyUri.of(copy, "&immutable=1")).use { connection ->
            val version = scalar(connection, "PRAGMA user_version")
            check(version == expectedVersion.toString()) { "the copy has database version $version, expected $expectedVersion" }
            val quick = scalar(connection, "PRAGMA quick_check")
            check(quick == "ok") { "the copy failed the integrity check ($quick)" }
        }
    }

    private fun scalar(
        connection: Connection,
        sql: String,
    ): String =
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use {
                it.next()
                it.getString(1)
            }
        }
}
