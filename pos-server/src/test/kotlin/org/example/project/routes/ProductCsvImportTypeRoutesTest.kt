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
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A product CSV row must name its `product_type`: the type drives the VAT/DSFinV-K mapping, so a
 * missing one is refused per row instead of silently becoming FOOD (consistent with FO-54, where the
 * product editor requires an explicit type).
 */
@DisplayName("Product CSV import: product_type is required")
@Tag("testdb")
class ProductCsvImportTypeRoutesTest {
    private suspend fun importCsv(
        client: HttpClient,
        token: String,
        csv: String,
    ): String {
        val response =
            client.submitFormWithBinaryData(
                url = "/api/products/import-csv/false",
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

    @Test
    fun `rows without a product_type or with an unknown one are refused, typed rows import`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                db.seed.defaultVatRates()
                db.seed.category("Getränke")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val catId = categoryId(db, "Getränke")
            val body =
                importCsv(
                    client,
                    token,
                    "product_number;name;price;category_id;product_type\n" +
                        "COLA;Cola;2.50;$catId;drinks\n" +
                        "WATER;Wasser;2.00;$catId;\n" +
                        "JUICE;Saft;3.00;$catId;JUICE\n",
                )

            assertTrue(body.contains("\"successCount\":1"), body)
            assertTrue(body.contains("\"errorCount\":2"), body)
            assertTrue(body.contains("Row 3: Missing 'product_type'"), body)
            assertTrue(body.contains("Row 4: Invalid 'product_type' value 'JUICE'"), body)
            assertEquals(ProductType.DRINKS, productType(db, "COLA"))
            assertNull(productTypeOrNull(db, "WATER"), "an untyped row must not be created as FOOD")
            assertNull(productTypeOrNull(db, "JUICE"))
        }

    @Test
    fun `a file without the product_type column refuses every row`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                db.seed.defaultVatRates()
                db.seed.category("Speisen")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val catId = categoryId(db, "Speisen")
            val body =
                importCsv(
                    client,
                    token,
                    "product_number;name;price;category_id\nSOUP;Suppe;4.50;$catId\n",
                )

            assertTrue(body.contains("\"successCount\":0"), body)
            assertTrue(body.contains("\"errorCount\":1"), body)
            assertTrue(body.contains("Missing 'product_type'"), body)
            assertNull(productTypeOrNull(db, "SOUP"))
        }

    private fun categoryId(
        db: TestDbScope,
        name: String,
    ): Int = db.sql.long("SELECT min(id) FROM product_category WHERE name = ?", name).toInt()

    private fun productType(
        db: TestDbScope,
        number: String,
    ): ProductType = productTypeOrNull(db, number)!!

    private fun productTypeOrNull(
        db: TestDbScope,
        number: String,
    ): ProductType? =
        db.sql
            .strings("SELECT product_type FROM product WHERE product_number = ? ORDER BY id LIMIT 1", number)
            .firstOrNull()
            ?.let(ProductType::valueOf)
}
