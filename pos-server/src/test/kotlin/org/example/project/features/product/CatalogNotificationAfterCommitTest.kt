package org.example.project.features.product

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.product.ChoiceGroupDto
import org.example.project.core.domain.dto.product.ProductChoiceGroupDto
import org.example.project.core.domain.dto.product.ProductDto
import org.example.project.core.domain.dto.product.ProductExtrasDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.features.product.domain.service.ChoiceGroupService
import org.example.project.features.product.domain.service.ProductChoiceGroupService
import org.example.project.features.product.domain.service.ProductExtrasAssignmentService
import org.example.project.features.product.domain.service.ProductExtrasService
import org.example.project.features.product.domain.service.ProductService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.choiceGroup
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.koin.core.context.GlobalContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Review Focus 2: a catalog write sends its data-change hints only after it has committed, in today's
 * order, and a write that rolls back announces nothing. Each test registers an observer SSE connection
 * on [NotificationHub]; the emit is enqueued synchronously, so by the time the suspend service call
 * returns the frames are queued. Extended by the later catalog tasks (products, choice groups, links).
 */
@Tag("testdb")
class CatalogNotificationAfterCommitTest {
    @AfterEach
    fun tearDown() = NotificationHub.resetForTest()

    /** A catalog hint as observed: entity type, operation and entity id. */
    private data class Hint(
        val type: ChangeEntityType,
        val operation: DataChangeOperation,
        val id: String?,
    )

    private val catalogTypes =
        setOf(
            ChangeEntityType.PRODUCT,
            ChangeEntityType.PRODUCT_EXTRA,
            ChangeEntityType.CHOICE_GROUP,
            ChangeEntityType.PRODUCT_CHOICE_GROUP,
            ChangeEntityType.PRODUCT_EXTRAS_ASSIGNMENT,
        )

    private suspend fun observe(): Channel<OutgoingFrame> {
        val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
        NotificationHub.addSseConnection(connectionId = "obs", employeeId = "obs", outgoing = out)
        return out
    }

    private fun Channel<OutgoingFrame>.drainHints(): List<Hint> {
        val hints = mutableListOf<Hint>()
        while (true) {
            val frame = tryReceive().getOrNull() ?: break
            val msg = (frame as? OutgoingFrame.Event)?.event?.message
            if (msg is NotificationDto.DataChangeNotificationDto && msg.entityType in catalogTypes) {
                hints += Hint(msg.entityType, msg.operation, msg.entityId)
            }
        }
        return hints
    }

    /** The scope of the running test, for the fixtures and reads below. */
    private lateinit var db: TestDbScope

    private fun <T> inKoin(block: suspend (employeeId: String) -> T) =
        testDbApp(
            setupData = { scope ->
                db = scope
                val manager = scope.seed.manager(employeeNumber = "CAT_MGR", username = "cat_mgr")
                runBlocking { block(manager.id.toString()) }
            },
        ) { _, _ -> }

    private inline fun <reified T : Any> get(): T = GlobalContext.get().get<T>()

    private fun create(name: String) = ProductExtrasDto.CreateProductExtrasRequestDto(name = name, price = "1.50")

    private fun update(
        name: String,
        isActive: Boolean,
    ) = ProductExtrasDto.UpdateProductExtrasRequestDto(name = name, price = "1.50", isActive = isActive)

    /** Two optional (min 0) groups that both place [extraId]; returns their ids ascending. */
    private fun placeInTwoGroups(extraId: Int): List<Int> =
        listOf("Beilagen", "Saucen").map { groupName -> db.seed.choiceGroup(groupName, options = listOf(extraId to "1.5000")) }.sorted()

    @Test
    fun `create sends exactly one PRODUCT_EXTRA CREATED hint for the new id`() =
        inKoin { employeeId ->
            val service = get<ProductExtrasService>()
            val out = observe()
            val created = service.createExtra(employeeId, create("NOTIFY_CREATE"))
            assertEquals(listOf(Hint(ChangeEntityType.PRODUCT_EXTRA, DataChangeOperation.CREATED, created.id.toString())), out.drainHints())
        }

    @Test
    fun `deactivating an extra placed in two groups sends PRODUCT_EXTRA UPDATED then CHOICE_GROUP UPDATED per group ascending`() =
        inKoin { employeeId ->
            val service = get<ProductExtrasService>()
            val extra = service.createExtra(employeeId, create("NOTIFY_UPDATE"))
            val groups = placeInTwoGroups(extra.id)
            val out = observe()

            service.updateExtra(employeeId, extra.id, update("NOTIFY_UPDATE", isActive = false))

            assertEquals(
                listOf(
                    Hint(ChangeEntityType.PRODUCT_EXTRA, DataChangeOperation.UPDATED, extra.id.toString()),
                    Hint(ChangeEntityType.CHOICE_GROUP, DataChangeOperation.UPDATED, groups[0].toString()),
                    Hint(ChangeEntityType.CHOICE_GROUP, DataChangeOperation.UPDATED, groups[1].toString()),
                ),
                out.drainHints(),
            )
        }

    @Test
    fun `deleting an extra placed in two groups sends the CHOICE_GROUP hints first, then PRODUCT_EXTRA DELETED`() =
        inKoin { employeeId ->
            val service = get<ProductExtrasService>()
            val extra = service.createExtra(employeeId, create("NOTIFY_DELETE"))
            val groups = placeInTwoGroups(extra.id)
            val out = observe()

            service.deleteExtra(employeeId, extra.id)

            assertEquals(
                listOf(
                    Hint(ChangeEntityType.CHOICE_GROUP, DataChangeOperation.UPDATED, groups[0].toString()),
                    Hint(ChangeEntityType.CHOICE_GROUP, DataChangeOperation.UPDATED, groups[1].toString()),
                    Hint(ChangeEntityType.PRODUCT_EXTRA, DataChangeOperation.DELETED, extra.id.toString()),
                ),
                out.drainHints(),
            )
        }

    @Test
    fun `a write whose entry-log row fails sends no hint and leaves no row`() =
        inKoin { _ ->
            val service = get<ProductExtrasService>()
            val out = observe()

            // "not-a-uuid" is not an employee id, so the entry-log row cannot be written: today the row is
            // already committed and the hint already sent by then; after the change the write rolls back.
            val outcome = runCatching { service.createExtra("not-a-uuid", create("NOTIFY_ROLLBACK")) }

            assertTrue(outcome.isFailure, "the write must fail")
            assertEquals(emptyList(), out.drainHints())
            val rows = db.sql.long("SELECT count(*) FROM product_extras WHERE name = ?", "NOTIFY_ROLLBACK")
            assertEquals(0L, rows, "a rolled-back write leaves no product_extras row")
        }

    private fun group(name: String) = ChoiceGroupDto.CreateChoiceGroupRequestDto(name = name)

    @Test
    fun `choice group create, update and delete each send exactly one CHOICE_GROUP hint for the group id`() =
        inKoin { employeeId ->
            val service = get<ChoiceGroupService>()
            val out = observe()

            val created = service.create(employeeId, group("NOTIFY_GROUP"))
            val id = created.id.toString()
            assertEquals(listOf(Hint(ChangeEntityType.CHOICE_GROUP, DataChangeOperation.CREATED, id)), out.drainHints())

            service.update(
                employeeId,
                created.id,
                ChoiceGroupDto.UpdateChoiceGroupRequestDto(name = "NOTIFY_GROUP2", minSelections = 0, maxSelections = 1, isActive = true),
            )
            assertEquals(listOf(Hint(ChangeEntityType.CHOICE_GROUP, DataChangeOperation.UPDATED, id)), out.drainHints())

            service.delete(employeeId, created.id)
            assertEquals(listOf(Hint(ChangeEntityType.CHOICE_GROUP, DataChangeOperation.DELETED, id)), out.drainHints())
        }

    @Test
    fun `a choice group write whose entry-log row fails sends no hint and leaves no row`() =
        inKoin { _ ->
            val service = get<ChoiceGroupService>()
            val out = observe()

            val outcome = runCatching { service.create("not-a-uuid", group("NOTIFY_GROUP_ROLLBACK")) }

            assertTrue(outcome.isFailure, "the write must fail")
            assertEquals(emptyList(), out.drainHints())
            val rows = db.sql.long("SELECT count(*) FROM choice_group WHERE name = ?", "NOTIFY_GROUP_ROLLBACK")
            assertEquals(0L, rows, "a rolled-back write leaves no choice_group row")
        }

    @Test
    fun `product create, update and delete each send exactly one PRODUCT hint for the product id`() =
        inKoin { employeeId ->
            val service = get<ProductService>()
            val categoryId = db.seed.category("Notify products").id
            val out = observe()

            val created =
                service.createProduct(
                    employeeId,
                    ProductDto.CreateProductRequestDto(
                        productNumber = "NOTIFY_P",
                        name = "Notify product",
                        description = null,
                        price = "2.50",
                        categoryId = categoryId,
                        productType = "FOOD",
                    ),
                )
            val id = created.id.toString()
            assertEquals(listOf(Hint(ChangeEntityType.PRODUCT, DataChangeOperation.CREATED, id)), out.drainHints())

            service.updateProduct(
                employeeId,
                created.id,
                ProductDto.UpdateProductRequestDto(
                    productNumber = "NOTIFY_P",
                    name = "Notify product 2",
                    description = null,
                    price = "2.75",
                    categoryId = categoryId,
                    productType = "FOOD",
                    isActive = true,
                ),
            )
            assertEquals(listOf(Hint(ChangeEntityType.PRODUCT, DataChangeOperation.UPDATED, id)), out.drainHints())

            assertEquals("DELETED", service.deleteProduct(employeeId, created.id))
            assertEquals(listOf(Hint(ChangeEntityType.PRODUCT, DataChangeOperation.DELETED, id)), out.drainHints())
        }

    @Test
    fun `a product write whose entry-log row fails sends no hint and leaves no row`() =
        inKoin { _ ->
            val service = get<ProductService>()
            val categoryId = db.seed.category("Notify rollback").id
            val out = observe()

            val outcome =
                runCatching {
                    service.createProduct(
                        "not-a-uuid",
                        ProductDto.CreateProductRequestDto(
                            productNumber = "NOTIFY_P_ROLLBACK",
                            name = "Rollback",
                            description = null,
                            price = "1.00",
                            categoryId = categoryId,
                            productType = "FOOD",
                        ),
                    )
                }

            assertTrue(outcome.isFailure, "the write must fail")
            assertEquals(emptyList(), out.drainHints())
            val rows = db.sql.long("SELECT count(*) FROM product WHERE product_number = ?", "NOTIFY_P_ROLLBACK")
            assertEquals(0L, rows, "a rolled-back write leaves no product row")
        }

    /** A category with one product and one choice group and one extra, ready for the link and assignment paths. */
    private class LinkFixture(
        val categoryId: Int,
        val productId: Long,
        val groupId: Int,
        val extraId: Int,
    )

    private suspend fun linkFixture(employeeId: String): LinkFixture {
        val categoryId = db.seed.category("Links").id
        val productId = db.seed.product(categoryId = categoryId, productNumber = "LINK_P").id
        val groupId = get<ChoiceGroupService>().create(employeeId, group("LINK_GROUP")).id
        val extraId = get<ProductExtrasService>().createExtra(employeeId, create("LINK_EXTRA")).id
        return LinkFixture(categoryId, productId, groupId, extraId)
    }

    @Test
    fun `attaching groups sends PRODUCT_CHOICE_GROUP UPDATED for the product and a bulk attach and remove send null-id hints`() =
        inKoin { employeeId ->
            val service = get<ProductChoiceGroupService>()
            val fixture = linkFixture(employeeId)
            val out = observe()
            out.drainHints()

            val attached = service.attach(employeeId, ProductChoiceGroupDto.AttachRequestDto(fixture.productId, listOf(fixture.groupId)))
            assertEquals(1, attached.totalCount)
            assertEquals(
                listOf(Hint(ChangeEntityType.PRODUCT_CHOICE_GROUP, DataChangeOperation.UPDATED, fixture.productId.toString())),
                out.drainHints(),
            )

            service.bulkAttachToCategory(employeeId, fixture.categoryId, listOf(fixture.groupId))
            assertEquals(listOf(Hint(ChangeEntityType.PRODUCT_CHOICE_GROUP, DataChangeOperation.CREATED, null)), out.drainHints())

            service.bulkRemoveFromCategory(employeeId, fixture.categoryId, fixture.groupId)
            assertEquals(listOf(Hint(ChangeEntityType.PRODUCT_CHOICE_GROUP, DataChangeOperation.DELETED, null)), out.drainHints())
        }

    @Test
    fun `a link write whose entry-log row fails sends no hint and leaves no link`() =
        inKoin { employeeId ->
            val service = get<ProductChoiceGroupService>()
            val fixture = linkFixture(employeeId)
            val out = observe()
            out.drainHints()

            val outcome =
                runCatching {
                    service.attach("not-a-uuid", ProductChoiceGroupDto.AttachRequestDto(fixture.productId, listOf(fixture.groupId)))
                }

            assertTrue(outcome.isFailure, "the write must fail")
            assertEquals(emptyList(), out.drainHints())
            assertEquals(0, service.getAll().totalCount, "a rolled-back write leaves no product_choice_group row")
        }

    @Test
    fun `assigning extras sends PRODUCT_EXTRAS_ASSIGNMENT CREATED for the product, a bulk assign for the category`() =
        inKoin { employeeId ->
            val service = get<ProductExtrasAssignmentService>()
            val fixture = linkFixture(employeeId)
            val out = observe()
            out.drainHints()

            val assigned = service.assignExtrasToProduct(employeeId, fixture.productId, listOf(fixture.extraId))
            assertEquals(listOf(fixture.extraId), assigned.map { it.extrasId })
            assertEquals(
                listOf(Hint(ChangeEntityType.PRODUCT_EXTRAS_ASSIGNMENT, DataChangeOperation.CREATED, fixture.productId.toString())),
                out.drainHints(),
            )

            val bulk = service.bulkAssignExtrasToCategory(employeeId, fixture.categoryId, listOf(fixture.extraId))
            assertEquals(0, bulk.assigned, "the pair already exists")
            assertEquals(
                listOf(Hint(ChangeEntityType.PRODUCT_EXTRAS_ASSIGNMENT, DataChangeOperation.CREATED, fixture.categoryId.toString())),
                out.drainHints(),
            )

            service.removeExtrasFromProduct(employeeId, fixture.productId, fixture.extraId)
            assertEquals(
                listOf(Hint(ChangeEntityType.PRODUCT_EXTRAS_ASSIGNMENT, DataChangeOperation.DELETED, fixture.productId.toString())),
                out.drainHints(),
            )
        }

    @Test
    fun `removing an unknown extras pair is a 404 and sends no hint`() =
        inKoin { employeeId ->
            val service = get<ProductExtrasAssignmentService>()
            val fixture = linkFixture(employeeId)
            val out = observe()
            out.drainHints()

            val failure = assertFailsWith<PosException> { service.removeExtrasFromProduct(employeeId, fixture.productId, fixture.extraId) }

            assertEquals(404, failure.httpStatus.value)
            assertEquals(emptyList(), out.drainHints())
        }
}
