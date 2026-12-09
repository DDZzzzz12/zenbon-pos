package org.example.project.features.order

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.tse.ProcessType
import org.example.project.features.order.domain.models.NewItemExtra
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.order.mapper.OrderLineView
import org.example.project.features.order.mapper.toGroupedOrderItemResponseDto
import org.example.project.features.order.mapper.toLineView
import org.example.project.features.product.domain.models.ChoiceGroupChange
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.sales.historicOrder
import org.example.project.testutils.seed.sales.markDeposit
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.updateProduct
import org.example.project.utils.builder.ProcessDataBuilder
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.test.assertEquals

/**
 * The grouped order-line DTOs (what `BillMapper`, the AVBestellung signer and the order responses read) built from
 * the records the SQL reads return are the ones the Exposed entities produced.
 *
 * The seed covers what the grouping is sensitive to: two custom prices `16.9` and `16.90`, a 15 % discount on
 * two identical lines, the same option in two choice groups (kept apart only by the group id), a deposit line
 * and a cancelled line. [CAPTURED] and [CAPTURED_PROCESS_DATA] are the entity outputs, taken by running this
 * test against the mapper before the line view existed; ids are replaced by their position in the seed so the
 * literal does not depend on the database.
 *
 * The entities `order.items` returned inside the creating transaction were NOT the written values: Exposed refreshed
 * a cached entity from the row it read back, so the AVBestellung payload signed the column scales (unit price 16.9000
 * for both custom lines, one Bestellzeile `2;"Schnitzel";16.90`) — [CAPTURED_PROCESS_DATA]. Views built from the
 * written values sign that payload only once set to the column scales; at the written scales the two custom lines
 * split into two Bestellzeilen.
 *
 * On TestDb (step 5 S4e): the two entity-only cases (re-read entities grouping, the cached entities' payload) are
 * gone with the entities — the first is what the record case below asserts on the same literal, the second's
 * payload is the literal the column-scale case now compares with.
 */
@Tag("testdb")
@DisplayName("Order lines group from records as they did from entities")
class OrderLineViewParityTest {
    private lateinit var db: TestDbScope
    private lateinit var seed: Seed

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
        seed = seedOrder()
    }

    @AfterEach
    fun tearDown() = db.close()

    @Test
    fun `records re-read from the database group like the entities`() {
        assertEquals(CAPTURED, encode(db.seed.read { recordViews() }.toGroupedOrderItemResponseDto()))
    }

    @Test
    fun `views of the written values at the column scales sign like the cached entities`() {
        val views =
            withWritten(db.seed.read { recordViews() }) { line ->
                Written(
                    unitPrice = line.unitPrice.setScale(MONEY_SCALE),
                    finalPrice = line.finalPrice.setScale(MONEY_SCALE),
                    discount = line.discount.setScale(DISCOUNT_SCALE),
                    extrasDelta = line.extrasDelta.setScale(MONEY_SCALE),
                )
            }
        assertEquals(CAPTURED_PROCESS_DATA, bestellung(views))
    }

    @Test
    fun `views of the written values at the written scales split the custom lines the entities merge`() {
        val views = withWritten(db.seed.read { recordViews() }) { it }
        assertEquals(
            "1;\"Schnitzel\";16.90\r1;\"Schnitzel\";16.90\r" + CAPTURED_PROCESS_DATA.substringAfter("\r"),
            bestellung(views),
        )
    }

    /** The seeded lines as the record reads return them, as views, in id order. */
    private fun recordViews(): List<OrderLineView> {
        val repositories = db.seed.repository<OrderItemRepository>()
        val records = repositories.bySession(seed.sessionId, null)
        val extras = repositories.extrasOf(records.map { it.id })
        return records.map { it.toLineView(extras[it.id].orEmpty()) }
    }

    /** [views] (in seed order) with the money [scaled] from what the seed wrote for each line. */
    private fun withWritten(
        views: List<OrderLineView>,
        scaled: (Written) -> Written,
    ): List<OrderLineView> =
        views.zip(seed.written).map { (view, written) ->
            val money = scaled(written)
            view.copy(
                unitPrice = money.unitPrice,
                finalPrice = money.finalPrice,
                discount = money.discount,
                extras = view.extras.map { it.copy(priceDelta = money.extrasDelta) },
            )
        }

    private fun bestellung(views: List<OrderLineView>): String =
        ProcessDataBuilder.build(processType = ProcessType.BESTELLUNG_V1, items = views.toGroupedOrderItemResponseDto())

    /** The money the seed wrote on one line, at the scales it wrote it (as `createOrder` computes it). */
    private data class Written(
        val unitPrice: BigDecimal,
        val finalPrice: BigDecimal,
        val discount: BigDecimal,
        val extrasDelta: BigDecimal,
    )

    /** The ids the seed created, in seed order, and what it wrote. */
    private data class Seed(
        val sessionId: Long,
        val orderId: Long,
        val itemIds: List<Long>,
        val productIds: List<Long>,
        val optionId: Int,
        val groupIds: List<Int>,
        val written: List<Written>,
    )

    private fun seedOrder(): Seed {
        val s = db.seed
        val tws = s.tableWithSession("OLV1")
        val vats = s.defaultVatRates()
        val category = s.category("OLV_Cat")
        val schnitzel = s.product(category.id, "Schnitzel", "OLV_S", "16.9000")
        val pils = s.product(category.id, "Pils \"hell\"", "OLV_P", "10.0000")
        val burger = s.product(category.id, "Burger", "OLV_B", "12.0000")
        val pfand = s.product(category.id, "Pfand 0,25", "OLV_D", "0.2500")
        s.markDeposit(pfand.id)
        s.updateProduct(schnitzel.id) { it.copy(enName = "Schnitzel EN") }
        val option = s.write { s.repository<ProductExtrasRepository>().create(ProductExtrasChange("Cheese", null, null, Decimal.parse("1.5000"), true)) }
        val groups =
            List(2) { n ->
                s.write { s.repository<ChoiceGroupRepository>().create(ChoiceGroupChange("Toppings $n", null, null, 0, 1, true)).id }
            }
        val owner = s.read { s.repository<org.example.project.features.table.domain.repository.TableSessionRepository>().findById(tws.sessionId) }!!.employeeId
        val order = s.historicOrder(tws.sessionId, owner, "ORD-OLV-1", currentTimeStamp(), "0")
        val normal = vats[0]
        val reduced = vats[1]

        val written = mutableListOf<Written>()

        fun line(
            product: Long,
            unitPrice: BigDecimal,
            vat: String,
            discount: BigDecimal = BigDecimal.ONE,
            extrasDelta: BigDecimal = BigDecimal.ZERO,
            customPrice: Boolean = false,
            status: ItemStatus = ItemStatus.OPEN,
            optionGroup: Int? = null,
        ): Long {
            val finalPrice = ((unitPrice + extrasDelta) * discount).setScale(2, RoundingMode.HALF_UP)
            written += Written(unitPrice, finalPrice, discount, extrasDelta)
            val item =
                s.orderLine(
                    tws.sessionId,
                    product,
                    vat,
                    unitPrice = unitPrice.toPlainString(),
                    finalPrice = finalPrice.toPlainString(),
                    status = status,
                    discount = discount.toPlainString(),
                    customPrice = customPrice,
                    orderId = order,
                )
            if (optionGroup != null) {
                s.write {
                    s.repository<OrderItemRepository>().insertExtras(
                        listOf(NewItemExtra(item, option.id, "Cheese", Decimal.parse(extrasDelta.toPlainString()), "Toppings", optionGroup, 1)),
                    )
                }
            }
            return item
        }

        val itemIds =
            listOf(
                line(schnitzel.id, BigDecimal("16.9"), normal, customPrice = true),
                line(schnitzel.id, BigDecimal("16.90"), normal, customPrice = true),
                line(pils.id, BigDecimal("10.0000"), normal, discount = BigDecimal.valueOf(0.85)),
                line(pils.id, BigDecimal("10.0000"), normal, discount = BigDecimal.valueOf(0.85)),
                line(burger.id, BigDecimal("12.0000"), reduced, extrasDelta = BigDecimal("1.50"), optionGroup = groups[0]),
                line(burger.id, BigDecimal("12.0000"), reduced, extrasDelta = BigDecimal("1.50"), optionGroup = groups[1]),
                line(pfand.id, BigDecimal("0.2500"), normal),
                line(pils.id, BigDecimal("10.0000"), normal, status = ItemStatus.CANCELLED),
            )
        return Seed(
            sessionId = tws.sessionId,
            orderId = order,
            itemIds = itemIds,
            productIds = listOf(schnitzel, pils, burger, pfand).map { it.id },
            optionId = option.id,
            groupIds = groups,
            written = written,
        )
    }

    /** [dtos] as JSON with every id replaced by its position in the seed (option 0, groups 0 and 1). */
    private fun encode(dtos: List<OrderItemDto.OrderItemResponseDto>): String =
        JSON.encodeToString(
            ListSerializer(OrderItemDto.OrderItemResponseDto.serializer()),
            dtos.map { dto ->
                dto.copy(
                    orderItemIds = dto.orderItemIds.map { seed.itemIds.indexOf(it).toLong() },
                    ordersId = dto.ordersId.map { if (it == seed.orderId) 0L else -1L }.toSet(),
                    product = dto.product.copy(productId = seed.productIds.indexOf(dto.product.productId).toLong()),
                    extras =
                        dto.extras?.map { option ->
                            option.copy(
                                optionId = option.optionId?.let { if (it == seed.optionId) 0 else -1 },
                                groupId = option.groupId?.let(seed.groupIds::indexOf),
                            )
                        },
                )
            },
        )

    private companion object {
        val JSON = Json { encodeDefaults = true }

        /** Scales of `t_order_item.unit_price`/`final_price`/`item_extras.price_delta_snapshot` and of `discount`. */
        const val MONEY_SCALE = 4
        const val DISCOUNT_SCALE = 2

        const val CAPTURED =
            """[{"orderItemIds":[0,1],"ordersId":[0],"product":{"productId":0,"productNumber":"OLV_S","productName":"Schnitzel","en":"Schnitzel EN","ch":null,"productType":"FOOD"},"unitPrice":"16.90","finalPrice":"33.80","chargedUnitPrice":"16.9000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":true,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":2,"extras":null},{"orderItemIds":[2,3],"ordersId":[0],"product":{"productId":1,"productNumber":"OLV_P","productName":"Pils \"hell\"","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"10.00","finalPrice":"17.00","chargedUnitPrice":"8.5000","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":0.85,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":2,"extras":null},{"orderItemIds":[4],"ordersId":[0],"product":{"productId":2,"productNumber":"OLV_B","productName":"Burger","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.00","finalPrice":"13.50","chargedUnitPrice":"13.5000","itemStatus":"OPEN","vatClass":"B","vatRate":"0.07","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":[{"optionId":0,"name":"Cheese","priceDelta":"1.5000","groupName":"Toppings","groupId":0,"quantity":1}]},{"orderItemIds":[5],"ordersId":[0],"product":{"productId":2,"productNumber":"OLV_B","productName":"Burger","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"12.00","finalPrice":"13.50","chargedUnitPrice":"13.5000","itemStatus":"OPEN","vatClass":"B","vatRate":"0.07","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":[{"optionId":0,"name":"Cheese","priceDelta":"1.5000","groupName":"Toppings","groupId":1,"quantity":1}]},{"orderItemIds":[6],"ordersId":[0],"product":{"productId":3,"productNumber":"OLV_D","productName":"Pfand 0,25","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"0.25","finalPrice":"0.25","chargedUnitPrice":"0.2500","itemStatus":"OPEN","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null},{"orderItemIds":[7],"ordersId":[0],"product":{"productId":1,"productNumber":"OLV_P","productName":"Pils \"hell\"","en":null,"ch":null,"productType":"FOOD"},"unitPrice":"10.00","finalPrice":"10.00","chargedUnitPrice":"10.0000","itemStatus":"CANCELLED","vatClass":"A","vatRate":"0.19","customPrice":false,"discount":1.0,"takeAway":false,"transferred":false,"sideNotes":null,"quantity":1,"extras":null}]"""

        const val CAPTURED_PROCESS_DATA =
            "2;\"Schnitzel\";16.90\r" +
                "2;\"Pils \"\"hell\"\"\";8.50\r" +
                "1;\"Burger\";13.50\r" +
                "1;\"Burger\";13.50\r" +
                "1;\"Pfand 0,25\";0.25\r" +
                "1;\"Pils \"\"hell\"\"\";10.00"
    }
}
