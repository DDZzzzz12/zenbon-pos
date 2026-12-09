package org.example.project.features.backup.data.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.example.project.db.archive.ArchiveManifest
import org.example.project.db.archive.BackupEngine
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * The backup container: `data/<table>.csv` per table, `files/<relative path>` for the document storage folder and
 * `metadata.json`, written last because the manifest is known only once every table is written (every reader,
 * old ones included, reads the whole ZIP before it looks at the metadata).
 *
 * `metadata.json` keeps every key a build before step 3 wrote (`backupDate`, `pgVersion`, `flywayVersion`,
 * `tableCount`, `tables`, `format`, `filesIncluded`, `documentStoragePath`) and adds `archiveFormat`, `engine` and
 * `manifest`, which an older build ignores.
 */
object ArchiveZip {
    const val METADATA = "metadata.json"
    private const val DATA_PREFIX = "data/"
    private const val FILES_PREFIX = "files/"
    private const val ARCHIVE_FORMAT = 2
    private val json = Json { ignoreUnknownKeys = true }

    /** What was written: the manifest and how many document files went in. */
    data class Written(
        val manifest: ArchiveManifest,
        val fileCount: Int,
    )

    suspend fun write(
        out: OutputStream,
        engine: BackupEngine,
        documentStoragePath: String,
    ): Written {
        val documents = File(documentStoragePath).takeIf { it.isDirectory }
        val productVersion = engine.productVersion()
        ZipOutputStream(out).use { zip ->
            val manifest =
                engine.write { table, write ->
                    zip.putNextEntry(ZipEntry("$DATA_PREFIX$table.csv"))
                    write { chunk -> zip.write(chunk.toByteArray(Charsets.UTF_8)) }
                    zip.closeEntry()
                }
            val fileCount = documents?.let { writeFiles(zip, it) } ?: 0
            zip.putNextEntry(ZipEntry(METADATA))
            zip.write(metadata(manifest, productVersion, documents != null, documentStoragePath).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            return Written(manifest, fileCount)
        }
    }

    /** Reads the whole archive; refuses one with no `metadata.json`, a malformed one, or a `files/` entry escaping its folder. */
    fun read(input: InputStream): ReadArchive {
        val csv = linkedMapOf<String, ByteArray>()
        val files = linkedMapOf<String, ByteArray>()
        var metadataText: String? = null
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name
                when {
                    name == METADATA -> metadataText = zip.readBytes().decodeToString()
                    name.startsWith(DATA_PREFIX) && name.endsWith(".csv") -> csv[name.removePrefix(DATA_PREFIX).removeSuffix(".csv")] = zip.readBytes()
                    name.startsWith(FILES_PREFIX) && !entry.isDirectory -> {
                        val relative = name.removePrefix(FILES_PREFIX)
                        if (relative.isNotEmpty()) files[safeRelative(relative)] = zip.readBytes()
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        val text = metadataText ?: throw InvalidArchive("missing metadata.json")
        val metadata =
            try {
                json.parseToJsonElement(text) as? JsonObject ?: throw InvalidArchive("metadata.json is not an object")
            } catch (e: InvalidArchive) {
                throw e
            } catch (e: Exception) {
                throw InvalidArchive("metadata.json is malformed: ${e.message}")
            }
        val manifest =
            metadata["manifest"]?.let {
                try {
                    json.decodeFromJsonElement(ArchiveManifest.serializer(), it)
                } catch (e: Exception) {
                    throw InvalidArchive("the manifest in metadata.json is malformed: ${e.message}")
                }
            }
        return ReadArchive(metadata, manifest, csv, files)
    }

    private fun metadata(
        manifest: ArchiveManifest,
        productVersion: String,
        filesIncluded: Boolean,
        documentStoragePath: String,
    ): String =
        Json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("backupDate", LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))
                put("pgVersion", productVersion)
                put("flywayVersion", if (manifest.schemaVersion > 0) manifest.schemaVersion.toString() else "unknown")
                put("tableCount", manifest.tables.size)
                put("tables", JsonArray(manifest.tables.keys.map { JsonPrimitive(it) }))
                put("format", "jdbc-copy-csv")
                put("filesIncluded", filesIncluded)
                put("documentStoragePath", documentStoragePath)
                put("archiveFormat", ARCHIVE_FORMAT)
                put("engine", manifest.engine)
                put("manifest", json.encodeToJsonElement(ArchiveManifest.serializer(), manifest))
            },
        )

    private fun writeFiles(
        zip: ZipOutputStream,
        storageDir: File,
    ): Int {
        val base = storageDir.toPath()
        var count = 0
        Files.walk(base).use { stream ->
            stream.filter { Files.isRegularFile(it) }.sorted().forEach { path ->
                zip.putNextEntry(ZipEntry(FILES_PREFIX + base.relativize(path).toString().replace(File.separatorChar, '/')))
                Files.newInputStream(path).use { it.copyTo(zip) }
                zip.closeEntry()
                count++
            }
        }
        return count
    }

    /** A `files/` path must stay inside the documents folder: no absolute path, no `..` segment. */
    private fun safeRelative(relative: String): String {
        val segments = relative.replace('\\', '/').split('/')
        if (relative.startsWith("/") || relative.startsWith("\\") || segments.any { it == ".." }) {
            throw InvalidArchive("the file entry files/$relative points outside the documents folder")
        }
        return relative
    }

    /** The ZIP is not a backup this build can read. */
    class InvalidArchive(
        message: String,
    ) : Exception(message)
}
