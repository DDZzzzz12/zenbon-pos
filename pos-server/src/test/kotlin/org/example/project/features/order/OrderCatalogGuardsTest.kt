package org.example.project.features.order

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.error.PosErrorCode
import org.example.project.features.order.domain.service.OrderService
import org.example.project.features.product.domain.models.ChoiceGroupChange
import org.example.project.features.product.domain.models.NewChoiceGroupOption
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Server half of two catalogue guards found by the emu19 QA pass, end to end through
 * `OrderService.createOrder`:
 *
 * - **MD-03** — a product with a REQUIRED choice group was booked at its base price when the order
 *   line omitted `selections` altogether (the legacy flat-extras fallback skipped the min check);
 *   `selections: []` was already refused.
 * - **MD-10** — the `VOU` voucher article could be ordered on a normal table and billed as a 0,00
 *   sale with no voucher behind it. Only the voucher sale may put it on a line.
 *
 * Each guard is paired with the path it must leave working.
 */
@Tag("testdb")
@DisplayName("Order create: required choice groups and voucher article (MD-03, MD-10)")
class OrderCatalogGuardsTest {
    private val deviceId = "catalog-guard-device"

    private data class Fixture(
        val employeeId: String,
        val tableId: Long,
        val sessionId: Long,
        val categoryId: Int,
    )

    private fun TestSeed.guardFixture(): Fixture {
        val manager = manager(employeeNumber = "CG_MGR", username = "cg_mgr")
        val category = category("CG_Cat")
        defaultVatRates()
        val tws = tableWithSession("CG_TBL")
        terminal(deviceId, "CG-CLIENT")
        return Fixture(manager.id.toString(), tws.tableId, tws.sessionId, category.id)
    }

    /** Attaches a pick-exactly-one group with one +2,50 option to [productId]; returns (groupId, optionId). */
    private fun TestSeed.attachRequiredGroup(productId: Long): Pair<Int, Int> =
        write {
            val groups = repository<ChoiceGroupRepository>()
            val group = groups.create(ChoiceGroupChange("CG_Size", null, null, minSelections = 1, maxSelections = 1, isActive = true))
            val option = repository<ProductExtrasRepository>().create(ProductExtrasChange("CG_Large", null, null, Decimal.parse("0.0000"), true))
            groups.replaceOptions(
                group.id,
                listOf(NewChoiceGroupOption(option.id, Decimal.parse("2.5000"), 0, false)),
            )
            repository<ProductChoiceGroupRepository>().replaceForProduct(productId, listOf(group.id))
            group.id to option.id
        }

    private fun order(
        fixture: Fixture,
        item: OrderItemDto.CreateOrderItemRequestDto,
        allowVoucherProduct: Boolean = false,
    ): OrderDto.OrderResponseDto =
        runBlocking {
            GlobalContext.get().get<OrderService>().createOrder(
                request =
                    OrderDto.CreateOrderRequestDto(
                        tableInfoId = fixture.sessionId,
                        tableId = fixture.tableId,
                        orderItems = listOf(item),
                    ),
                employeeId = fixture.employeeId,
                deviceId = deviceId,
                actorCapabilities = emptySet(),
                allowVoucherProduct = allowVoucherProduct,
            )
        }

    @Test
    fun `MD-03 a line omitting selections for a product with a required group is refused`() =
        testDbApp(
            setupData = { db ->
                val fixture = db.seed.guardFixture()
                val seed = db.seed
                val product =
                    seed.product(fixture.categoryId, name = "CG_Pizza", productNumber = "CG_P1", price = "3.3000")
                seed.attachRequiredGroup(product.id)

                val noSelections = assertFailsWith<PosException> { order(fixture, line(product.id)) }
                assertEquals(PosErrorCode.CHOICE_SELECTION_INVALID, noSelections.code)
                assertEquals(400, noSelections.httpStatus.value)

                // Legacy flat extras carry no group, so they cannot satisfy the required group either.
                val legacyExtras =
                    assertFailsWith<PosException> {
                        order(fixture, line(product.id).copy(extras = listOf(seed.attachRequiredGroupOptionOf(product.id))))
                    }
                assertEquals(PosErrorCode.CHOICE_SELECTION_INVALID, legacyExtras.code)
            },
        ) { _, _ -> }

    @Test
    fun `MD-03 a valid selection and a product without groups still order`() =
        testDbApp(
            setupData = { db ->
                val fixture = db.seed.guardFixture()
                val seed = db.seed
                val pizza =
                    seed.product(fixture.categoryId, name = "CG_Pizza", productNumber = "CG_P1", price = "3.3000")
                val (groupId, optionId) = seed.attachRequiredGroup(pizza.id)
                val plain =
                    seed.product(fixture.categoryId, name = "CG_Water", productNumber = "CG_P2", price = "2.0000")

                val withSelection =
                    order(
                        fixture,
                        line(pizza.id).copy(
                            selections = listOf(OrderItemDto.SelectedOptionRequestDto(optionId = optionId, groupId = groupId, quantity = 1)),
                        ),
                    )
                assertEquals(0, BigDecimal("5.80").compareTo(BigDecimal(withSelection.orderTotal)), "3,30 + 2,50")

                // No groups attached: omitting selections is the normal till request and must stay valid.
                val noGroups = order(fixture, line(plain.id, unitPrice = "2.00"))
                assertEquals(0, BigDecimal("2.00").compareTo(BigDecimal(noGroups.orderTotal)))
            },
        ) { _, _ -> }

    @Test
    fun `a line sending both extras and selections is refused, an empty extras list is not`() =
        testDbApp(
            setupData = { db ->
                val fixture = db.seed.guardFixture()
                val seed = db.seed
                val pizza =
                    seed.product(fixture.categoryId, name = "CG_Pizza", productNumber = "CG_P1", price = "3.3000")
                val (groupId, optionId) = seed.attachRequiredGroup(pizza.id)
                val selections = listOf(OrderItemDto.SelectedOptionRequestDto(optionId = optionId, groupId = groupId, quantity = 1))

                // The extras would be silently dropped (selections win), under-pricing the line.
                val both = assertFailsWith<PosException> { order(fixture, line(pizza.id).copy(selections = selections, extras = listOf(optionId))) }
                assertEquals(PosErrorCode.VALIDATION_FAILED, both.code)
                assertEquals(400, both.httpStatus.value)

                val emptyExtras = order(fixture, line(pizza.id).copy(selections = selections, extras = emptyList()))
                assertEquals(0, BigDecimal("5.80").compareTo(BigDecimal(emptyExtras.orderTotal)), "3,30 + 2,50")
            },
        ) { _, _ -> }

    @Test
    fun `MD-10 the voucher article is refused as a plain order line`() =
        testDbApp(
            setupData = { db ->
                val fixture = db.seed.guardFixture()
                val seed = db.seed
                val voucher =
                    seed.product(
                        fixture.categoryId,
                        name = "Gutschein",
                        productNumber = "VOU",
                        price = "0.0000",
                        productType = ProductType.VOUCHER,
                    )

                val refused = assertFailsWith<PosException> { order(fixture, line(voucher.id, unitPrice = "0.00")) }
                assertEquals(PosErrorCode.VOUCHER_PRODUCT_NOT_ORDERABLE, refused.code)
                assertEquals(400, refused.httpStatus.value)
            },
        ) { _, _ -> }

    @Test
    fun `MD-10 the voucher sale's own order path may still book the voucher article`() =
        testDbApp(
            setupData = { db ->
                val fixture = db.seed.guardFixture()
                val seed = db.seed
                val voucher =
                    seed.product(
                        fixture.categoryId,
                        name = "Gutschein",
                        productNumber = "VOU",
                        price = "0.0000",
                        productType = ProductType.VOUCHER,
                    )

                // ProductType.VOUCHER maps to the 0 % VAT class "C" (taxed at redemption).
                seed.vat("C", "Zero", "0.0000")

                // Exactly what VoucherServiceImpl.createTableSessionVoucher sends.
                val booked =
                    order(
                        fixture,
                        line(voucher.id, unitPrice = "0.00").copy(sideNotes = "VOUCHER: V-1"),
                        allowVoucherProduct = true,
                    )
                assertEquals(1, booked.orderItems.size)
            },
        ) { _, _ -> }

    private fun line(
        productId: Long,
        unitPrice: String = "3.30",
    ) = OrderItemDto.CreateOrderItemRequestDto(productId = productId, unitPrice = unitPrice, quantity = 1)

    /** The option id of the (single) required group attached to [productId]. */
    private fun TestSeed.attachRequiredGroupOptionOf(productId: Long): Int =
        read {
            val groupId = repository<ProductChoiceGroupRepository>().getGroupIdsForProduct(productId).single()
            repository<ChoiceGroupRepository>().options(groupId).single().optionId
        }
}
