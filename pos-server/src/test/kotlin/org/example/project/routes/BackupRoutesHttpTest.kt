package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.accounting.datevSetting
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Success and refusal contract of `POST /api/v1/backup/create`, `GET /api/v1/backup/config`,
 * `GET /api/v1/backup/directories` and `GET /api/v1/backup/list`. Every directory involved is a temp directory the
 * test creates; the streamed backup is held in memory and never written to disk.
 */
@Tag("testdb")
class BackupRoutesHttpTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun tempDir(): File = Files.createTempDirectory("backup-http").toFile()

    @Test
    fun `create streams a ZIP attachment with CSV entries and needs no request body`() {
        // The archive also carries the document folder: point it at an empty temp directory, never the real one.
        val documents = tempDir()
        try {
            testDbApp(setupData = { db ->
                db.seed.shop()
                db.seed.admin()
                db.seed.datevSetting(
                    db.seed.firstShop().shopId,
                    ConfigKey.DOCUMENT_STORAGE_CONFIG,
                    buildJsonObject { put("path", documents.absolutePath) },
                )
            }) { client, db ->
                try {
                    val token = TestAuthHelper.loginAsAdmin(client)

                    val res = client.post("/api/v1/backup/create") { bearerAuth(token) }

                    assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
                    assertEquals(ContentType.Application.Zip, res.contentType()?.withoutParameters())
                    val disposition = res.headers[HttpHeaders.ContentDisposition].orEmpty()
                    assertTrue(Regex("""attachment;.*pos_backup_\d{8}_\d{6}\.zip""").containsMatchIn(disposition), disposition)
                    val names = mutableListOf<String>()
                    ZipInputStream(ByteArrayInputStream(res.bodyAsBytes())).use { zip ->
                        generateSequence { zip.nextEntry }.forEach { names += it.name }
                    }
                    assertTrue(names.isNotEmpty(), "the archive must hold the dumped tables")
                    assertTrue(names.any { it.contains("employees") }, "the employees table is part of every backup: $names")
                } finally {
                    db.seed.datevSetting(
                        db.seed.firstShop().shopId,
                        ConfigKey.DOCUMENT_STORAGE_CONFIG,
                        buildJsonObject { put("path", "") },
                    )
                }
            }
        } finally {
            documents.deleteRecursively()
        }
    }

    @Test
    fun `config returns the stored backup settings and defaults for the rest`() {
        val folder = tempDir()
        try {
            testDbApp(setupData = {
                it.seed.shop()
                it.seed.admin()
            }) { client, _ ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val saved =
                    client.put("/api/v1/backup/config") {
                        bearerAuth(token)
                        setBody(
                            TextContent(
                                """{"defaultBackupPath":${JsonPrimitive(folder.absolutePath)},"autoEnabled":false,"retentionCount":5}""",
                                ContentType.Application.Json,
                            ),
                        )
                    }
                assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())

                val res = client.get("/api/v1/backup/config") { bearerAuth(token) }

                assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
                val body = obj(res.bodyAsText())
                assertEquals(folder.absolutePath, body.getValue("defaultBackupPath").jsonPrimitive.content)
                assertEquals(5, body.getValue("retentionCount").jsonPrimitive.int)
                assertEquals(false, body.getValue("autoEnabled").jsonPrimitive.boolean)
                assertEquals(
                    2L * 1024 * 1024 * 1024,
                    body
                        .getValue("maxUploadBytes")
                        .jsonPrimitive.content
                        .toLong(),
                )
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun `directories lists the sub-directories of a path sorted, without hidden ones or files`() {
        val root = tempDir()
        try {
            File(root, "beta").mkdir()
            File(root, "Alpha").mkdir()
            File(root, ".hidden").mkdir()
            File(root, "file.txt").writeText("x")
            testDbApp(setupData = {
                it.seed.shop()
                it.seed.admin()
            }) { client, _ ->
                val token = TestAuthHelper.loginAsAdmin(client)

                val res = client.get("/api/v1/backup/directories?path=${root.absolutePath}") { bearerAuth(token) }

                assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
                val body = obj(res.bodyAsText())
                assertEquals(root.absolutePath, body.getValue("currentPath").jsonPrimitive.content)
                assertEquals(root.parentFile.absolutePath, body.getValue("parentPath").jsonPrimitive.content)
                assertEquals(
                    listOf("Alpha", "beta"),
                    body.getValue("entries").jsonArray.map {
                        it.jsonObject
                            .getValue("name")
                            .jsonPrimitive.content
                    },
                )
                assertTrue(body.getValue("canWrite").jsonPrimitive.boolean)

                assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/backup/directories?path=${root.absolutePath}/missing") { bearerAuth(token) }.status)
                assertEquals(
                    HttpStatusCode.NotFound,
                    client.get("/api/v1/backup/directories?path=${File(root, "file.txt").absolutePath}") { bearerAuth(token) }.status,
                    "a file is not a directory",
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `list returns the archives of a directory with their sizes, newest first, and ignores other files`() {
        val dir = tempDir()
        try {
            File(dir, "old.zip").apply {
                writeBytes(ByteArray(10))
                setLastModified(1_700_000_000_000)
            }
            File(dir, "new.dump").apply {
                writeBytes(ByteArray(25))
                setLastModified(1_800_000_000_000)
            }
            File(dir, "notes.txt").writeText("not a backup")
            testDbApp(setupData = {
                it.seed.shop()
                it.seed.admin()
            }) { client, _ ->
                val token = TestAuthHelper.loginAsAdmin(client)

                val res = client.get("/api/v1/backup/list?directory=${dir.absolutePath}") { bearerAuth(token) }

                assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
                val body = obj(res.bodyAsText())
                assertEquals(dir.absolutePath, body.getValue("directory").jsonPrimitive.content)
                val backups = body.getValue("backups").jsonArray.map { it.jsonObject }
                assertEquals(listOf("new.dump", "old.zip"), backups.map { it.getValue("filename").jsonPrimitive.content })
                assertEquals(
                    listOf(25L, 10L),
                    backups.map {
                        it
                            .getValue("sizeBytes")
                            .jsonPrimitive.content
                            .toLong()
                    },
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * A missing folder is an empty list, not an error: the back office asks for the configured default folder, which
     * does not exist yet on a fresh install, and a 404 there would show an error on the backup screen. The route KDoc
     * still lists 404 (only `GET /directories` answers it); that is a documentation mismatch, not pinned here.
     */
    @Test
    fun `list of a directory that does not exist is empty, not an error`() {
        val dir = tempDir()
        try {
            testDbApp(setupData = {
                it.seed.shop()
                it.seed.admin()
            }) { client, _ ->
                val token = TestAuthHelper.loginAsAdmin(client)
                val res = client.get("/api/v1/backup/list?directory=${dir.absolutePath}/missing") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
                assertEquals(0, obj(res.bodyAsText()).getValue("backups").jsonArray.size)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `all four need the administrator`() =
        testDbApp(setupData = { it.seed.manager() }) { client, _ ->
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v1/backup/create").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/backup/config").status)
            val manager = TestAuthHelper.loginAsManager(client)
            assertEquals(HttpStatusCode.Forbidden, client.post("/api/v1/backup/create") { bearerAuth(manager) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/backup/config") { bearerAuth(manager) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/backup/directories") { bearerAuth(manager) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/backup/list") { bearerAuth(manager) }.status)
        }
}
