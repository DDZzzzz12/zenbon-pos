package org.example.project.database

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.assertEquals

/**
 * The embedded Postgres the server runs on syncs to disk and waits for the WAL flush on commit. zonky (the embedded-Postgres library)
 * starts with `-F` (fsync off) and `synchronous_commit=off`, which acknowledges a commit before it is on disk; a crash could then lose a
 * TSE-signed bill that the till was already told is booked.
 */
@Tag("postgres")
class EmbeddedPostgresDurabilityTest {
    @Test
    fun `the embedded server commits durably - synchronous_commit and fsync are on`() {
        val dataDir = Files.createTempDirectory("pg-durability").toFile()
        val port = ServerSocket(0).use { it.localPort }
        val manager = EmbeddedDatabaseManager(port = port, dataDirectory = File(dataDir, "pg").path)
        try {
            manager.start()
            DriverManager
                .getConnection(
                    "jdbc:postgresql://localhost:${manager.getPort()}/${manager.getDatabaseName()}",
                    manager.getUsername(),
                    manager.getPassword(),
                ).use { c ->
                    fun show(name: String) =
                        c.createStatement().use { s ->
                            s.executeQuery("SHOW $name").use { r ->
                                r.next()
                                r.getString(1)
                            }
                        }
                    assertEquals("on", show("synchronous_commit"))
                    assertEquals("on", show("fsync"))
                }
        } finally {
            manager.stop()
            dataDir.deleteRecursively()
        }
    }
}
