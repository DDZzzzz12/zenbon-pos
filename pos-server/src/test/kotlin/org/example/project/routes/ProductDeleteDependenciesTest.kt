package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.features.product.domain.repository.FavouriteProductRepository
import org.example.project.features.product.domain.repository.ProductExtrasAssignmentRepository
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.attachChoiceGroup
import org.example.project.testutils.seed.boolOrNull
import org.example.project.testutils.seed.choiceGroup
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.extra
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.sales.promotion
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `DELETE /api/products/{id}` against every table that points at a product (QA admin19 FAIL-B).
 *
 * The test schema is the fresh-install baseline (`postgres-baseline.sql`) on embedded Postgres: its foreign keys carry no
 * `ON DELETE CASCADE`, which is exactly where deleting a product with a choice group used to fail
 * with an FK violation and a 500. Configuration (placements, favourites, an option's product link)
 * is removed with the product; history (an order line, a promotion) turns the delete into a
 * deactivation.
 */
@DisplayName("DELETE /api/products/{id} — dependencies")
@Tag("testdb")
class ProductDeleteDependenciesTest {
    private var productId = 0L
    private var groupId = 0
    private var extraId = 0

    private fun seedProduct(db: TestDbScope) {
        db.seed.manager()
        val category = db.seed.category()
        productId = db.seed.createProduct(category.id).id
    }

    private fun attachChoiceGroup(db: TestDbScope) {
        groupId = db.seed.choiceGroup("Beilage")
        db.seed.attachChoiceGroup(productId, groupId)
    }

    private fun attachExtraFavouriteAndLink(db: TestDbScope) {
        extraId = db.seed.extra("Extra Käse", price = "1.5000", linkedProductId = productId)
        val assignments = db.seed.repository<ProductExtrasAssignmentRepository>()
        db.seed.write { assignments.createIfAbsent(productId, extraId) }
        val favourites = db.seed.repository<FavouriteProductRepository>()
        db.seed.write { favourites.replaceSlots(listOf(productId), limit = 1) }
    }

    private fun targetWithPromotion(
        db: TestDbScope,
        createdBy: UUID,
    ) = db.seed.promotion(
        name = "Aktion",
        discountType = DiscountType.FIXED_AMOUNT,
        discountValue = "1.0000",
        scope = PromotionScope.ITEM_SPECIFIC,
        createdBy = createdBy,
        targetProductId = productId,
        isActive = false,
    )

    private fun productRow(db: TestDbScope): Boolean? =
        db.sql
            .rows("SELECT is_active FROM product WHERE id = ?", productId)
            .singleOrNull()
            ?.boolOrNull("is_active")

    private fun productOfItem(
        db: TestDbScope,
        itemId: Long,
    ): Long = db.sql.long("SELECT product_id FROM t_order_item WHERE id = ?", itemId)

    @Test
    fun `hard-deletes a product with a choice group and leaves the group in place`() =
        testDbApp(setupData = { db ->
            seedProduct(db)
            attachChoiceGroup(db)
        }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val response = client.delete("/api/products/$productId") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())

            assertNull(productRow(db), "product row should be gone")
            assertEquals(0L, db.sql.long("SELECT count(*) FROM product_choice_group WHERE group_id = ?", groupId))
            assertNotNull(db.sql.rows("SELECT id FROM choice_group WHERE id = ?", groupId).singleOrNull())
        }

    /** The PRODUCT/DELETE audit row of this test's product. */
    private fun deleteAuditRow(db: TestDbScope) =
        db.sql
            .rows(
                "SELECT entity_name, message FROM entry_log WHERE type = ? AND operation = ? AND entity_id = ?",
                ChangeEntityType.PRODUCT.name,
                LogOperation.DELETE.name,
                productId.toString(),
            ).single()
            .let { it["entity_name"] as String to it["message"] as String? }

    @Test
    fun `a hard delete is audited under the product's name, not the outcome`() =
        testDbApp(setupData = { db -> seedProduct(db) }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val response = client.delete("/api/products/$productId") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertNull(productRow(db))

            // QA admin21 NOTE-b21: the row read "DELETED / Deleted product 'DELETED'".
            val (entityName, message) = deleteAuditRow(db)
            assertEquals("Test Product", entityName)
            assertEquals("Deleted product 'Test Product'", message)
        }

    @Test
    fun `a delete that only deactivates says so in the audit row`() =
        testDbApp(setupData = { db ->
            db.seed.manager()
            val (_, session) = db.seed.tableWithSession("T1")
            val item = db.seed.orderItemInSession(session, ItemStatus.OPEN)
            productId = productOfItem(db, item)
        }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            client.delete("/api/products/$productId") { bearerAuth(token) }
            val expectedName = db.sql.string("SELECT name FROM product WHERE id = ?", productId)
            val (entityName, message) = deleteAuditRow(db)
            assertEquals(expectedName, entityName)
            assertTrue(message.orEmpty().startsWith("Deactivated product '$expectedName'"), message)
        }

    @Test
    fun `hard-deletes a product with extras, a favourite rank and a linked option`() =
        testDbApp(setupData = { db ->
            seedProduct(db)
            attachExtraFavouriteAndLink(db)
        }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val response = client.delete("/api/products/$productId") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())

            assertNull(productRow(db))
            assertEquals(0L, db.sql.long("SELECT count(*) FROM product_extras_assignment"))
            assertEquals(0L, db.sql.long("SELECT count(*) FROM favourite_product"))
            val extra = db.sql.rows("SELECT linked_product_id FROM product_extras WHERE id = ?", extraId).single()
            assertNull(extra["linked_product_id"], "the option survives, unlinked")
        }

    @Test
    fun `deactivates instead when a promotion targets the product`() =
        testDbApp(setupData = { db ->
            seedProduct(db)
            attachChoiceGroup(db)
            val manager = db.seed.employeeByUsername("manager").id
            targetWithPromotion(db, manager)
        }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val response = client.delete("/api/products/$productId") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())

            assertEquals(false, productRow(db), "product should be kept, inactive")
            assertEquals(
                1L,
                db.sql.long("SELECT count(*) FROM product_choice_group WHERE product_id = ?", productId),
                "a deactivated product keeps its configuration",
            )
        }

    @Test
    fun `deactivates instead when an order line references the product`() =
        testDbApp(setupData = { db ->
            db.seed.manager()
            val (_, session) = db.seed.tableWithSession("T1")
            val item =
                db.seed.orderItemInSession(
                    session,
                    ItemStatus.OPEN,
                )
            productId = productOfItem(db, item)
        }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val response = client.delete("/api/products/$productId") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertFalse(productRow(db) ?: true, "product should be kept, inactive")
        }

    @Test
    fun `unknown product answers 404`() =
        testDbApp(setupData = { db -> db.seed.manager() }) { client, db ->
            val token = TestAuthHelper.loginAsManager(client)
            val response = client.delete("/api/products/999999") { bearerAuth(token) }
            assertEquals(HttpStatusCode.NotFound, response.status, response.bodyAsText())
        }
}
