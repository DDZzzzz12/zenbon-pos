package org.example.project.features.product

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.product.ProductDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.product.domain.service.ProductService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.setProductImageUrl
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Review Focus 1: a product's image file is deleted only after the write that dropped it has committed.
 * A committed replace or hard delete removes the old file once; a write that rolls back (its entry-log row
 * cannot be written) leaves the old file, the old row and no hint; a delete that only deactivates keeps it.
 *
 * The document storage path is a temporary directory, bound through a Koin override of the configuration
 * manager, so no test touches a real installation's files.
 */
@Tag("testdb")
class ProductImageAfterCommitTest {
    private val root: File = Files.createTempDirectory("product-images-test").toFile()
    private val images = File(root, "product-images").apply { mkdirs() }

    @AfterEach
    fun tearDown() {
        NotificationHub.resetForTest()
        root.deleteRecursively()
    }

    private val storageOverride =
        module {
            single<IShopConfigurationManager> {
                object : IShopConfigurationManager by ShopConfigurationManager {
                    override suspend fun getDocumentStoragePath(): String = root.absolutePath
                }
            }
        }

    /** The scope of the running test, for the reads below. */
    private lateinit var db: TestDbScope

    private fun <T> inKoin(
        seed: TestSeed.() -> Long,
        block: suspend (employeeId: String, productId: Long) -> T,
    ) = testDbApp(
        setupData = { scope ->
            db = scope
            val manager = scope.seed.manager(employeeNumber = "IMG_MGR", username = "img_mgr")
            val productId = scope.seed.seed()
            runBlocking { block(manager.id.toString(), productId) }
        },
        overrides = listOf(storageOverride),
    ) { _, _ -> }

    private fun service(): ProductService = GlobalContext.get().get()

    /** An image file in the storage directory and its wire URL. */
    private fun image(name: String): Pair<File, String> = File(images, name).apply { writeText(name) } to "api/products/images/$name"

    private fun TestSeed.plainProduct(): Long = product(category("Img").id, "Img product", "IMG_1").id

    private fun storedImageUrl(productId: Long): String? = db.sql.strings("SELECT image_url FROM product WHERE id = ?", productId).singleOrNull()

    private fun update(
        productId: Long,
        imageUrl: String?,
    ): ProductDto.UpdateProductRequestDto {
        val current = checkNotNull(db.seed.read { db.seed.repository<ProductRepository>().findById(productId) })
        return ProductDto.UpdateProductRequestDto(
            productNumber = current.productNumber,
            name = current.name,
            description = current.description,
            price = "9.99",
            categoryId = current.categoryId,
            productType = current.productType.name,
            isActive = true,
            imageUrl = imageUrl,
        )
    }

    private suspend fun observe(): Channel<OutgoingFrame> {
        val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
        NotificationHub.addSseConnection(connectionId = "obs", employeeId = "obs", outgoing = out)
        return out
    }

    private fun Channel<OutgoingFrame>.productHints(): Int {
        var hints = 0
        while (true) {
            val frame = tryReceive().getOrNull() ?: break
            val msg = (frame as? OutgoingFrame.Event)?.event?.message
            if (msg is NotificationDto.DataChangeNotificationDto && msg.entityType == ChangeEntityType.PRODUCT) hints++
        }
        return hints
    }

    @Test
    fun `a committed update that replaces the image deletes the old file, and the response carries the new URL`() {
        val (oldFile, oldUrl) = image("old.png")
        val (newFile, newUrl) = image("new.png")
        inKoin(seed = { plainProduct().also { setProductImageUrl(it, oldUrl) } }) { employeeId, productId ->
            val response = service().updateProduct(employeeId, productId, update(productId, newUrl))

            assertEquals(newUrl, response.imageUrl)
            assertFalse(oldFile.exists(), "the replaced image is deleted after the commit")
            assertTrue(newFile.exists(), "the new image stays")
            assertEquals(newUrl, storedImageUrl(productId))
        }
    }

    @Test
    fun `an update that rolls back keeps the old file, the old URL and sends no hint`() {
        val (oldFile, oldUrl) = image("kept.png")
        val (_, newUrl) = image("other.png")
        inKoin(seed = { plainProduct().also { setProductImageUrl(it, oldUrl) } }) { _, productId ->
            val out = observe()

            // "not-a-uuid" is no employee id, so the entry-log row cannot be written and the write fails.
            val outcome = runCatching { service().updateProduct("not-a-uuid", productId, update(productId, newUrl)) }

            assertTrue(outcome.isFailure, "the write must fail")
            assertTrue(oldFile.exists(), "a rolled-back update must not delete the old image")
            assertEquals(oldUrl, storedImageUrl(productId), "the row keeps the old URL")
            assertEquals(0, out.productHints(), "a rolled-back write sends no PRODUCT hint")
        }
    }

    @Test
    fun `a delete that only deactivates keeps the file`() {
        val (file, url) = image("history.png")
        inKoin(
            seed = {
                val session = tableWithSession("T1")
                val item = orderItemInSession(session.sessionId, ItemStatus.OPEN)
                db.sql.long("SELECT product_id FROM t_order_item WHERE id = ?", item).also { setProductImageUrl(it, url) }
            },
        ) { employeeId, productId ->
            assertEquals("INACTIVE", service().deleteProduct(employeeId, productId))

            assertTrue(file.exists(), "a deactivated product keeps its image")
            assertEquals(url, storedImageUrl(productId))
        }
    }

    @Test
    fun `a hard delete removes the file`() {
        val (file, url) = image("gone.png")
        inKoin(seed = { plainProduct().also { setProductImageUrl(it, url) } }) { employeeId, productId ->
            assertEquals("DELETED", service().deleteProduct(employeeId, productId))

            assertFalse(file.exists(), "a hard-deleted product's image is deleted after the commit")
            assertEquals(0L, db.sql.long("SELECT count(*) FROM product WHERE id = ?", productId))
        }
    }
}
