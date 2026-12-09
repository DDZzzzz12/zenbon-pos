package org.example.project.features.table

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.locationType
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `POST /api/tables/import-csv/{overwrite}`: the per-row outcome (imported, duplicate skipped, failed), the one
 * `bulk-import` entry-log row, a create after the import getting a fresh id, and the overwrite mode updating by
 * `table_id`. The location type is matched by its name in upper case, so the fixture adds one named `TERRASSE`.
 * On TestDb.
 */
@Tag("testdb")
@DisplayName("Table CSV import: row outcomes, bulk entry-log row, ids, overwrite")
class TableImportTest {
    private data class LogRow(
        val type: ChangeEntityType,
        val operation: LogOperation,
        val entityName: String,
        val message: String?,
        val employee: String?,
    )

    private data class TableRow(
        val number: String,
        val seats: Int?,
        val locationTypeId: Long,
    )

    private var terrasse = 0L

    private fun TestDbScope.seedTables() {
        seed.admin()
        seed.shop()
        terrasse = seed.locationType("TERRASSE", "Terrace", "露台")
        seed.table("E1", seats = 2, locationTypeId = terrasse)
    }

    private suspend fun importCsv(
        client: HttpClient,
        token: String,
        overwrite: Boolean,
        csv: String,
    ): JsonObject {
        val response =
            client.submitFormWithBinaryData(
                url = "/api/tables/import-csv/$overwrite",
                formData =
                    formData {
                        append(
                            "file",
                            csv.toByteArray(),
                            Headers.build {
                                append(HttpHeaders.ContentType, "text/csv")
                                append(HttpHeaders.ContentDisposition, "filename=\"tables.csv\"")
                            },
                        )
                    },
            ) { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return testJson.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    private fun TestDbScope.bulkRows(): List<LogRow> =
        sql.rows("SELECT type, operation, entity_name, message, employee_id FROM entry_log WHERE entity_id = 'bulk-import' ORDER BY id").map {
            LogRow(
                ChangeEntityType.valueOf(it["type"] as String),
                LogOperation.valueOf(it["operation"] as String),
                it["entity_name"] as String,
                it["message"] as String?,
                it["employee_id"]?.toString(),
            )
        }

    private fun TestDbScope.adminId(): String = seed.employeeByUsername("admin").id.toString()

    /** Every table on the fixture's location type (setup may have provisioned a VOUCHER table elsewhere). */
    private fun TestDbScope.tables(): Map<Long, TableRow> =
        sql.rows("SELECT table_id, table_number, seats, location_type_id FROM r_table WHERE location_type_id = ? ORDER BY table_id", terrasse).associate {
            it.long("table_id") to TableRow(it["table_number"] as String, it.longOrNull("seats")?.toInt(), it.long("location_type_id"))
        }

    private fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.int

    @Test
    fun `a new row imports, a duplicate is skipped as a success and an unknown location fails, with one bulk entry-log row`() =
        testDbApp(setupData = { it.seedTables() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val result =
                importCsv(
                    client,
                    token,
                    overwrite = false,
                    csv = "table_number;seats;location_type\nN1;4;terrasse\nE1;6;terrasse\nX1;2;nowhere\n",
                )

            assertEquals(3, result.int("totalRows"), result.toString())
            // A duplicate row is skipped (it writes nothing) but, as it always has, counts towards successCount:
            // skippedCount is what is neither a success nor an error, and a skipped duplicate is reported as a success.
            assertEquals(2, result.int("successCount"), result.toString())
            assertEquals(0, result.int("skippedCount"), result.toString())
            assertEquals(1, result.int("errorCount"), result.toString())
            assertEquals("TABLE: 2 imported, 1 failed", result.getValue("message").jsonPrimitive.content)
            assertEquals(listOf("Row 4: Unknown location_type: nowhere"), result.getValue("errors").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(
                listOf(
                    LogRow(
                        ChangeEntityType.RTABLE,
                        LogOperation.CREATE,
                        "CSV Import: 2 tables imported",
                        "Bulk imported 2 tables from CSV (1 failed)",
                        db.adminId(),
                    ),
                ),
                db.bulkRows(),
            )
            val byNumber = db.tables().values.associateBy { it.number }
            assertEquals(TableRow("N1", 4, terrasse), byNumber["N1"])
            assertEquals(TableRow("E1", 2, terrasse), byNumber["E1"], "the duplicate row leaves the stored table alone")
            assertEquals(setOf("E1", "N1"), byNumber.keys)

            val idsBefore = db.sql.longs("SELECT table_id FROM r_table")
            val created =
                client.post("/api/tables") {
                    bearerAuth(token)
                    setBody(TextContent("""{"tableNumber":"A1","seats":2,"locationTypeId":$terrasse}""", ContentType.Application.Json))
                }
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val newId =
                testJson
                    .parseToJsonElement(created.bodyAsText())
                    .jsonObject
                    .getValue("id")
                    .jsonPrimitive.long
            assertTrue(idsBefore.all { newId > it }, "id $newId must be above every imported id $idsBefore")
        }

    @Test
    fun `overwrite mode updates the table named by table_id`() =
        testDbApp(setupData = { it.seedTables() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val existing =
                db
                    .tables()
                    .entries
                    .single { it.value.number == "E1" }
                    .key

            val result =
                importCsv(
                    client,
                    token,
                    overwrite = true,
                    csv = "table_id;table_number;seats;location_type\n$existing;E9;6;Terrasse\n",
                )

            assertEquals(1, result.int("successCount"), result.toString())
            assertEquals(0, result.int("errorCount"), result.toString())
            assertEquals(mapOf(existing to TableRow("E9", 6, terrasse)), db.tables())
        }
}
