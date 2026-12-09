package org.example.project.features.zBon

import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.zBon.data.service.ZBonPfandAggregator
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Tag("testdb")
class ZBonPfandAggregatorTest {
    private lateinit var db: TestDbScope

    @BeforeEach fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach fun teardown() {
        db.close()
    }

    @Test
    fun `buckets deposit and return by vat rate, ignores plain products, suppresses zero`() {
        val seed = db.seed
        seed.shop()
        val vats = seed.defaultVatRates() // [0]=19%, [1]=7%
        val cat = seed.category("C")
        val drink = seed.product(cat.id, "Cola", "COLA").id
        val pfand = seed.product(cat.id, "Pfand Einweg", "PF25").id
        val leergut = seed.product(cat.id, "Leergut Einweg", "LG25").id
        // No product repository writes the two flags with a chosen value; the old fixture set them on the entity.
        seed.rows.update("product", mapOf("is_deposit" to true), mapOf("id" to pfand))
        seed.rows.update("product", mapOf("is_deposit_return" to true), mapOf("id" to leergut))
        val session = seed.tableWithSession("T1").sessionId

        fun item(
            productId: Long,
            price: String,
            vatIdx: Int,
        ) = seed.orderItem(session, productId, price, vats[vatIdx], ItemStatus.PAID)

        val items =
            listOf(
                item(drink, "2.00", 0),
                item(pfand, "0.25", 0),
                item(pfand, "0.25", 0),
                item(leergut, "-0.25", 0),
                item(pfand, "0.15", 1), // 7% deposit (unusual but valid)
            )

        // The closing's reads: the items as records, their products in one batch.
        val agg =
            seed.read {
                val records = seed.repository<OrderItemRepository>().findByIds(items)
                val products = seed.repository<ProductRepository>().findByIds(records.map { it.productId }.distinct())
                ZBonPfandAggregator.aggregate(records, products)
            }
        assertEquals(0, BigDecimal("0.50").compareTo(agg.getValue("19").deposit))
        assertEquals(0, BigDecimal("-0.25").compareTo(agg.getValue("19").returned))
        assertEquals(0, BigDecimal("0.15").compareTo(agg.getValue("7").deposit))
        assertEquals(0, BigDecimal.ZERO.compareTo(agg.getValue("7").returned))
        assertNull(agg["0"]) // no 0% pfand
    }
}
