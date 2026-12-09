package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.utils.SystemRecords
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The three catalog CSV imports (categories, products, extras) write exactly one bulk `entry_log`
 * row per run, name and message as the routes always wrote them, and never touch system rows or
 * rewind an id sequence.
 */
@DisplayName("Catalog CSV imports: bulk audit row, system rows, id sequences")
@Tag("testdb")
class CatalogCsvImportAuditTest {
    private data class LogRow(
        val type: ChangeEntityType,
        val operation: LogOperation,
        val entityId: String,
        val entityName: String,
        val message: String?,
        val employee: String?,
    )

    private suspend fun importCsv(
        client: HttpClient,
        token: String,
        path: String,
        csv: String,
    ): String {
        val response =
            client.submitFormWithBinaryData(
                url = path,
                formData =
                    formData {
                        append(
                            "file",
                            csv.toByteArray(),
                            Headers.build {
                                append(HttpHeaders.ContentType, "text/csv")
                                append(HttpHeaders.ContentDisposition, "filename=\"import.csv\"")
                            },
                        )
                    },
            ) { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.bodyAsText()
    }

    private fun bulkRows(db: TestDbScope): List<LogRow> =
        db.sql
            .rows("SELECT type, operation, entity_id, entity_name, message, employee_id FROM entry_log WHERE entity_id = ?", "bulk-import")
            .map {
                LogRow(
                    ChangeEntityType.valueOf(it["type"] as String),
                    LogOperation.valueOf(it["operation"] as String),
                    it["entity_id"] as String,
                    it["entity_name"] as String,
                    it["message"] as String?,
                    it["employee_id"]?.toString(),
                )
            }

    @Test
    fun `each import writes exactly one bulk entry-log row for the caller`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                db.seed.defaultVatRates()
                db.seed.category("Getraenke")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val adminId =
                db.seed
                    .employeeByUsername("admin")
                    .id
                    .toString()
            val catId = db.sql.long("SELECT min(id) FROM product_category")

            importCsv(client, token, "/api/product-categories/import-csv/false", "id;name\n500;Snacks\n501;Suppen\n")
            importCsv(
                client,
                token,
                "/api/products/import-csv/false",
                "product_number;name;price;category_id;product_type\nCOLA;Cola;2.50;$catId;DRINKS\n",
            )
            importCsv(client, token, "/api/product-extras/import-csv/false", "name;price\nKaese;0.50\nSpeck;0.80\n")

            val rows = bulkRows(db).associateBy { it.type }
            assertEquals(3, bulkRows(db).size)
            assertEquals(
                LogRow(
                    ChangeEntityType.CATEGORY,
                    LogOperation.CREATE,
                    "bulk-import",
                    "CSV Import: 2 categories imported",
                    "Bulk imported 2 categories from CSV (0 failed)",
                    adminId,
                ),
                rows[ChangeEntityType.CATEGORY],
            )
            assertEquals(
                LogRow(
                    ChangeEntityType.PRODUCT,
                    LogOperation.CREATE,
                    "bulk-import",
                    "CSV Import: 1 products imported",
                    "Bulk imported 1 products from CSV (0 failed)",
                    adminId,
                ),
                rows[ChangeEntityType.PRODUCT],
            )
            assertEquals(
                LogRow(
                    ChangeEntityType.PRODUCT_EXTRA,
                    LogOperation.CREATE,
                    "bulk-import",
                    "CSV Import: 2 extras imported",
                    "Bulk imported 2 product extras from CSV (0 failed)",
                    adminId,
                ),
                rows[ChangeEntityType.PRODUCT_EXTRA],
            )
        }

    @Test
    fun `an overwrite import naming a system category or the voucher product skips it and changes nothing`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                db.seed.defaultVatRates()
                db.seed.category(SystemRecords.PFAND_CATEGORY_NAME)
                val voucherCategory = db.seed.category(SystemRecords.VOUCHER_CATEGORY_NAME)
                db.seed.createProduct(voucherCategory.id, "Voucher", "VOU", productType = ProductType.VOUCHER)
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val pfandId = db.sql.long("SELECT id FROM product_category WHERE name = ?", SystemRecords.PFAND_CATEGORY_NAME)
            val voucherCat = db.sql.long("SELECT id FROM product_category WHERE name = ?", SystemRecords.VOUCHER_CATEGORY_NAME)
            val voucherId = db.seed.productByNumber("VOU").id

            val categories =
                importCsv(client, token, "/api/product-categories/import-csv/true", "id;name\n$pfandId;Renamed\n")
            assertTrue(categories.contains("\"successCount\":0"), categories)
            assertTrue(categories.contains("\"skippedCount\":1"), categories)
            val products =
                importCsv(
                    client,
                    token,
                    "/api/products/import-csv/true",
                    "id;product_number;name;price;category_id;product_type\n$voucherId;VOU;Hacked;9.99;$voucherCat;FOOD\n",
                )
            assertTrue(products.contains("\"successCount\":0"), products)
            assertTrue(products.contains("\"skippedCount\":1"), products)

            assertEquals(SystemRecords.PFAND_CATEGORY_NAME, db.sql.string("SELECT name FROM product_category WHERE id = ?", pfandId))
            val voucher = db.seed.productByNumber("VOU")
            assertEquals(voucherId, voucher.id)
            assertEquals("Voucher", voucher.name)
            assertEquals(ProductType.VOUCHER, voucher.productType)
        }

    @Test
    fun `a product imported after a hard-deleted higher id gets a fresh id above it`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                db.seed.defaultVatRates()
                val category = db.seed.category("Getraenke")
                db.seed.createProduct(category.id, "Low", "LOW")
                db.seed.createProduct(category.id, "High", "HIGH")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val catId = db.sql.long("SELECT min(id) FROM product_category")
            val highId = db.seed.productByNumber("HIGH").id
            db.seed.rows.delete("product", mapOf("id" to highId))

            importCsv(
                client,
                token,
                "/api/products/import-csv/false",
                "product_number;name;price;category_id;product_type\nNEW;Neu;1.00;$catId;DRINKS\n",
            )

            val newId = db.seed.productByNumber("NEW").id
            assertTrue(newId > highId, "id $newId must be above the hard-deleted $highId")
        }
}
