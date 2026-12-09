package org.example.project.features.backup

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.example.project.db.EngineKind
import org.example.project.db.archive.ArchiveManifest
import org.example.project.db.archive.ArchiveSink
import org.example.project.db.archive.ArchiveSource
import org.example.project.db.archive.BackupEngine
import org.example.project.db.archive.RestoreSteps
import org.example.project.db.archive.TableManifest
import org.example.project.features.backup.data.service.ArchiveZip
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ArchiveZipTest {
    @TempDir
    lateinit var docs: File

    private val manifest = ArchiveManifest(137, "POSTGRES", mapOf("bill" to TableManifest(1, mapOf("total" to "1.5000"))))

    private val engine =
        object : BackupEngine {
            override val kind = EngineKind.POSTGRES

            override suspend fun productVersion() = "PostgreSQL 16"

            override suspend fun schemaVersion() = 137

            override suspend fun hasRows(table: String) = false

            override suspend fun write(sink: ArchiveSink): ArchiveManifest {
                sink.table("bill") { emit ->
                    emit("id,total\n")
                    emit("1,1.5000\n")
                }
                return manifest
            }

            override suspend fun checkRestorable(source: ArchiveSource) = error("not used")

            override suspend fun restore(
                source: ArchiveSource,
                steps: RestoreSteps,
            ) = error("not used")
        }

    @Test
    fun `write then read keeps data, files and metadata`() {
        File(docs, "2026/03/Rechnung-März.pdf").apply { parentFile.mkdirs() }.writeText("pdf")
        val out = ByteArrayOutputStream()
        runBlocking { ArchiveZip.write(out, engine, docs.absolutePath) }
        val read = ArchiveZip.read(ByteArrayInputStream(out.toByteArray()))
        assertEquals("id,total\n1,1.5000\n", read.csv.getValue("bill").decodeToString())
        assertEquals("pdf", read.files.getValue("2026/03/Rechnung-März.pdf").decodeToString())
        assertEquals(manifest, read.manifest)
        assertEquals(137, read.schemaVersion)
        assertEquals(docs.absolutePath, read.documentStoragePath)
        // Every key a build before step 3 wrote, with its old type.
        val meta = read.metadata
        listOf("backupDate", "pgVersion", "flywayVersion", "format", "documentStoragePath").forEach { assertTrue(meta[it] is JsonPrimitive, it) }
        assertEquals("137", (meta["flywayVersion"] as JsonPrimitive).content)
        assertEquals("jdbc-copy-csv", (meta["format"] as JsonPrimitive).content)
        assertEquals(JsonArray(listOf(JsonPrimitive("bill"))), meta["tables"])
        assertEquals("1", (meta["tableCount"] as JsonPrimitive).content)
        assertEquals("true", (meta["filesIncluded"] as JsonPrimitive).content)
    }

    @Test
    fun `an archive without a manifest reads its version from flywayVersion`() {
        val read = ArchiveZip.read(ByteArrayInputStream(zip("metadata.json" to """{"backupDate":"x","flywayVersion":"95"}""")))
        assertEquals(null, read.manifest)
        assertEquals(95, read.schemaVersion)
        assertEquals(null, ArchiveZip.read(ByteArrayInputStream(zip("metadata.json" to """{"flywayVersion":"unknown"}"""))).schemaVersion)
    }

    @Test
    fun `a file entry escaping the documents folder is refused`() {
        listOf("files/../../etc/passwd", "files//abs", "files/a/../../b").forEach { name ->
            assertFailsWith<ArchiveZip.InvalidArchive>(name) {
                ArchiveZip.read(ByteArrayInputStream(zip("metadata.json" to "{}", name to "x")))
            }
        }
    }

    @Test
    fun `no metadata json is refused`() {
        assertFailsWith<ArchiveZip.InvalidArchive> { ArchiveZip.read(ByteArrayInputStream(zip("data/bill.csv" to "id\n"))) }
    }

    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            entries.forEach { (name, text) ->
                z.putNextEntry(ZipEntry(name))
                z.write(text.toByteArray())
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
