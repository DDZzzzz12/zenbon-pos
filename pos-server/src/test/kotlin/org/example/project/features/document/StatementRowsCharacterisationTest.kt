package org.example.project.features.document

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.datetime.toKotlinLocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.Snapshots
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.bankAccount
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * Pins **every stored column** of `bank_statement` and `bank_statement_transaction` after three real
 * uploads through the upload route: the CAMT.053 fixture, the MT940 fixture, and an overlapping
 * re-export of the CAMT file (the byte edit [StatementImportEndToEndTest] uses). The other statement
 * tests spot-check a few columns; this one renders all of them, plus each upload's processing status
 * and import notices.
 *
 * One bank account carries the CAMT file's IBAN and none the MT940's, so the upload's account
 * assignment is pinned in both outcomes: assigned (the CAMT statements) and left unassigned (MT940).
 *
 * Ids are replaced by their ordinal within the test (`A1`, `D1`, `S1`, `T3`, …, also inside the foreign
 * keys), `created_at`/`updated_at` by `set`/`null`, and decimals by `toPlainString()`, so the snapshot
 * holds only what the writer and the duplicate marker decided.
 *
 * Recorded on the Exposed writer, before the statement writers moved to the shared engine, and never
 * re-recorded while they move. A diff is a defect in the code, not in the snapshot. Since step 5 S4f the rows are
 * read with plain JDBC on TestDb (PostgreSQL) in the table's column order, which is the order the snapshot holds.
 *
 * Entry ids follow file order since slice 6 Task 3 (old batch insert order differed): re-recorded then,
 * the 7 entry lines whose ids moved and nothing else.
 */
@Tag("testdb")
@DisplayName("Stored statement rows of real imports (characterisation)")
class StatementRowsCharacterisationTest {
    private fun fixture(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/corpus/$name")) {
            "missing test fixture /corpus/$name"
        }.use { it.readBytes() }

    /** As [StatementImportEndToEndTest]: document storage in a throwaway directory. */
    private suspend fun useTemporaryStorage(
        client: HttpClient,
        root: File,
    ) {
        val token = TestAuthHelper.loginAsAdmin(client)
        val body =
            buildJsonObject {
                put("path", root.absolutePath)
                put("maxUploadSizeMb", 20)
            }.toString()
        val response =
            client.put("/api/v1/config/1/document-storage") {
                bearerAuth(token)
                setBody(TextContent(body, ContentType.Application.Json))
            }
        assertEquals(HttpStatusCode.OK, response.status, "document-storage config must be accepted")
        ShopConfigurationManager.refreshConfiguration()
    }

    private suspend fun upload(
        client: HttpClient,
        filename: String,
        bytes: ByteArray,
    ): DocumentDto.DocumentResponseDto {
        val token = TestAuthHelper.loginAsManager(client)
        val response =
            client.post("/api/documents/upload") {
                bearerAuth(token)
                setBody(
                    MultiPartFormDataContent(
                        formData {
                            append("fileType", "BANK_STATEMENT")
                            append(
                                key = "file",
                                value = bytes,
                                headers =
                                    Headers.build {
                                        append(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString())
                                        append(HttpHeaders.ContentDisposition, "filename=\"$filename\"")
                                    },
                            )
                        },
                    ),
                )
            }
        assertEquals(HttpStatusCode.Created, response.status, "uploading $filename must succeed")
        return response.body()
    }

    @Test
    fun `the stored rows of a CAMT and an MT940 import, and of an overlapping re-export`() {
        val root = File(System.getProperty("java.io.tmpdir"), "statement-rows-${System.nanoTime()}").also { it.mkdirs() }
        try {
            testDbApp(setupData = { db ->
                db.seed.shop()
                db.seed.admin()
                db.seed.manager()
            }) { client, db ->
                useTemporaryStorage(client, root)
                val camtAccount = db.camtAccount()
                val camt = fixture("camt053-statement.xml")
                val reExport = (String(camt, Charsets.UTF_8) + "\n<!-- re-export -->\n").toByteArray(Charsets.UTF_8)

                val uploads =
                    listOf(
                        upload(client, "kontoauszug.xml", camt),
                        upload(client, "kontoauszug.sta", fixture("mt940-statement.sta")),
                        upload(client, "kontoauszug-nachtrag.xml", reExport),
                    )

                val documents = Ordinals("D", uploads.map { it.id })
                val accounts = Ordinals("A", listOf(camtAccount))
                val statementRows = db.rowsOf("bank_statement")
                val transactionRows = db.rowsOf("bank_statement_transaction")
                val statements = Ordinals("S", statementRows.map { it.value("id") as Long })
                val transactions = Ordinals("T", transactionRows.map { it.value("id") as Long })
                val statementLabels =
                    mapOf(
                        "id" to statements,
                        "source_document_id" to documents,
                        "bank_account_id" to accounts,
                        "overlapping_statement_id" to statements,
                    )
                val transactionLabels =
                    mapOf(
                        "id" to transactions,
                        "statement_id" to statements,
                        "duplicate_of_transaction_id" to transactions,
                    )
                val lines =
                    statementRows.map { "bank_statement|" + render(it, statementLabels) } +
                        transactionRows.map { "bank_statement_transaction|" + render(it, transactionLabels) }
                val outcomes =
                    uploads.mapIndexed { index, dto ->
                        "upload ${index + 1}|processingStatus=${dto.processingStatus}|statementImportNotices=${dto.statementImportNotices}"
                    }

                Snapshots.assertMatches("statement-rows.snapshot.txt", lines + outcomes)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** The bank account the CAMT fixture's IBAN resolves to; the MT940 fixture's IBAN has none. */
    private fun TestDbScope.camtAccount(): Long {
        val shopId = seed.read { seed.repository<ShopInfoRepository>().first()!!.shopId }
        return seed.bankAccount(shopId, iban = "DE87200500001234567890", bankName = "Testbank").id
    }

    /** Every row of [table] in id order, as (column name, value) pairs in the table's column order. */
    private fun TestDbScope.rowsOf(table: String): List<List<Pair<String, Any?>>> =
        sql.query("SELECT * FROM $table ORDER BY id", emptyArray()) { rs ->
            val meta = rs.metaData
            buildList {
                while (rs.next()) {
                    add(
                        (1..meta.columnCount).map { index ->
                            val value =
                                when (val raw = rs.getObject(index)) {
                                    is java.sql.Timestamp -> raw.toLocalDateTime().toKotlinLocalDateTime()
                                    else -> raw
                                }
                            meta.getColumnName(index) to value
                        },
                    )
                }
            }
        }

    private fun List<Pair<String, Any?>>.value(column: String): Any? = first { it.first == column }.second

    /** One stored row as the snapshot spells it (timestamps in the kotlinx text form, as the Exposed rows rendered). */
    private fun render(
        row: List<Pair<String, Any?>>,
        labels: Map<String, Ordinals>,
    ): String =
        row.joinToString("|") { (column, raw) ->
            val value =
                when {
                    column == "created_at" || column == "updated_at" -> if (raw == null) "null" else "set"
                    labels.containsKey(column) -> raw?.let { labels.getValue(column).of(it as Long) } ?: "null"
                    raw is BigDecimal -> raw.toPlainString()
                    raw is String -> raw.replace("\r", "\\r").replace("\n", "\\n")
                    else -> raw.toString()
                }
            "$column=$value"
        }

    /** Replaces ids by `<prefix><ordinal>` in the order given; an id outside that list renders as `?<id>`. */
    private class Ordinals(
        private val prefix: String,
        ids: List<Long>,
    ) {
        private val ordinals = ids.withIndex().associate { (index, id) -> id to index + 1 }

        fun of(id: Long): String = ordinals[id]?.let { "$prefix$it" } ?: "?$id"
    }
}
