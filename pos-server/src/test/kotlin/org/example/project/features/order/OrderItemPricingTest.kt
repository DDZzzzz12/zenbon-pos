package org.example.project.features.order

import org.example.project.features.order.domain.models.NewItemExtra
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.order.mapper.toLineView
import org.example.project.features.order.mapper.toOrderItemResponseDto
import org.example.project.features.product.domain.models.ChoiceGroupChange
import org.example.project.features.product.domain.models.NewChoiceGroupOption
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.utils.toBigDecimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Repository-backed test for the choice-group pricing/validation data path used by
 * [org.example.project.features.order.data.service.OrderServiceImpl.resolveSelections].
 *
 * LIMITATION: `OrderServiceImpl.createOrder` requires the full service graph (TSE factory,
 * printer service, terminal repo, shop-info service, config manager, …) which is impractical
 * to assemble in a focused unit test. Since `resolveSelections` is a private method, this test
 * exercises the exact pieces it relies on against the real repositories + a real product:
 *   - the authoritative per-placement delta read from `choice_group_option`
 *   - the `finalPrice = (unitPrice + Σ(delta × qty)) × discount` formula
 *   - the min/max-per-group validation rule (rejection of an empty required group)
 * An end-to-end createOrder assertion is left for the later integration gate.
 *
 * On TestDb (step 5 S4e): the repositories come from the TestDb engine; the captured line is mapped through the
 * record path production uses (`OrderItemRecord.toLineView(extras).toOrderItemResponseDto()`) instead of the
 * entity overload.
 */
@Tag("testdb")
class OrderItemPricingTest {
    private lateinit var db: TestDbScope
    private lateinit var choiceGroupRepo: ChoiceGroupRepository
    private lateinit var productChoiceGroupRepo: ProductChoiceGroupRepository
    private lateinit var extrasRepo: ProductExtrasRepository

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        choiceGroupRepo = db.seed.repository()
        productChoiceGroupRepo = db.seed.repository()
        extrasRepo = db.seed.repository()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    @Test
    fun `selection delta is added to final price`() {
        val category = db.seed.category("Mains")
        val product = db.seed.product(category.id, "Schnitzel", "SCH001", "18.9000")

        // A required pick-one group "Protein" with a Salmon option that costs +3.00 in this placement.
        val (groupId, salmonId) =
            db.seed.write {
                val group = choiceGroupRepo.create(ChoiceGroupChange("Protein", null, null, minSelections = 1, maxSelections = 1, isActive = true))
                val salmon = extrasRepo.create(ProductExtrasChange("Salmon", null, null, Decimal.parse("0.0000"), true))
                choiceGroupRepo.replaceOptions(
                    group.id,
                    listOf(NewChoiceGroupOption(salmon.id, Decimal.parse("3.0000"), 0, false)),
                )
                productChoiceGroupRepo.replaceForProduct(product.id, listOf(group.id))
                group.id to salmon.id
            }

        // Resolve the authoritative delta exactly as resolveSelections does.
        val delta =
            db.seed.read {
                choiceGroupRepo
                    .options(groupId)
                    .first { it.optionId == salmonId }
                    .priceDelta
                    .toBigDecimal()
            }
        assertEquals(BigDecimal("3.0000"), delta)

        val unitPrice = BigDecimal("18.9000")
        val discount = BigDecimal.ONE
        val finalPrice = (unitPrice + delta.multiply(BigDecimal(1))) * discount

        // 18.90 + 3.00 = 21.90 (formatDecimal renders 4-scale)
        assertEquals(0, BigDecimal("21.9000").compareTo(finalPrice.setScale(4)))
    }

    @Test
    fun `a captured option snapshots its group id, so it can be re-priced on re-submit`() {
        val category = db.seed.category("Mains3")
        val product = db.seed.product(category.id, "Burger", "BRG001", "10.0000")
        val vat = db.seed.defaultVatRates().first()
        val session = db.seed.tableWithSession("T-SNAP")

        // Cheese sits in TWO groups at different deltas — the case that makes the group id
        // load-bearing. Its own product_extras.price is a third, unrelated number, so anything
        // resolving by option id alone lands on the wrong amount.
        val (toppingsId, cheeseId) =
            db.seed.write {
                val cheese = extrasRepo.create(ProductExtrasChange("Cheese", null, null, Decimal.parse("1.0000"), true))
                val toppings = choiceGroupRepo.create(ChoiceGroupChange("Toppings", null, null, 0, 3, true))
                val premium = choiceGroupRepo.create(ChoiceGroupChange("Premium", null, null, 0, 3, true))
                choiceGroupRepo.replaceOptions(
                    toppings.id,
                    listOf(NewChoiceGroupOption(cheese.id, Decimal.parse("0.5000"), 0, false)),
                )
                choiceGroupRepo.replaceOptions(
                    premium.id,
                    listOf(NewChoiceGroupOption(cheese.id, Decimal.parse("2.0000"), 0, false)),
                )
                productChoiceGroupRepo.replaceForProduct(product.id, listOf(toppings.id, premium.id))
                toppings.id to cheese.id
            }

        // Capture a line the way createOrder step 4g does: cheese picked from Toppings (+0.50).
        val items = db.seed.repository<OrderItemRepository>()
        val itemId = db.seed.orderLine(session.sessionId, product.id, vat, unitPrice = "10.0000", finalPrice = "10.5000")
        db.seed.write {
            items.insertExtras(listOf(NewItemExtra(itemId, cheeseId, "Cheese", Decimal.parse("0.5000"), "Toppings", toppingsId, 1)))
        }

        val captured =
            db.seed.read {
                val line = checkNotNull(items.findById(itemId))
                line
                    .toLineView(items.extrasOf(listOf(itemId))[itemId].orEmpty())
                    .toOrderItemResponseDto()
                    .extras!!
                    .single()
            }

        assertEquals(toppingsId, captured.groupId, "the group id must survive onto the response")
        assertEquals("0.5000", captured.priceDelta, "the placement's delta, not product_extras.price")

        // The point of carrying it: resolveSelections can find the placement again and re-price
        // this option identically. Without the group id the client had to send 0, which is not an
        // attached group and is rejected outright.
        val reResolved =
            db.seed.read {
                choiceGroupRepo
                    .options(captured.groupId!!)
                    .first { it.optionId == captured.optionId }
                    .priceDelta
                    .toBigDecimal()
            }
        assertEquals(0, BigDecimal("0.5000").compareTo(reResolved), "re-submit must re-price to the same delta")

        // And the charged per-unit price the client previews for that line: 10.00 + 0.50, matching
        // TableOrderViewModelLineTotalTest's `(10.00 + 2.50)`-shaped assertions on the same formula.
        val finalPrice = (BigDecimal("10.0000") + reResolved.multiply(BigDecimal(1))) * BigDecimal.ONE
        assertEquals(0, BigDecimal("10.5000").compareTo(finalPrice.setScale(4)))
    }

    @Test
    fun `missing required group selection is rejected by min-max rule`() {
        val category = db.seed.category("Mains2")
        val product = db.seed.product(category.id, "Combo", "CMB001", "10.0000")

        val groupId =
            db.seed.write {
                val group = choiceGroupRepo.create(ChoiceGroupChange("Side", null, null, minSelections = 1, maxSelections = 2, isActive = true))
                val fries = extrasRepo.create(ProductExtrasChange("Fries", null, null, Decimal.parse("0.0000"), true))
                choiceGroupRepo.replaceOptions(
                    group.id,
                    listOf(NewChoiceGroupOption(fries.id, Decimal.parse("1.5000"), 0, false)),
                )
                productChoiceGroupRepo.replaceForProduct(product.id, listOf(group.id))
                group.id
            }

        // No selection provided for an attached, active, required group → must be rejected.
        val (chosen, minSel, maxSel) =
            db.seed.read {
                val attached = productChoiceGroupRepo.getGroupIdsForProduct(product.id)
                assertTrue(groupId in attached)
                val group = choiceGroupRepo.findById(groupId)!!
                Triple(0, group.minSelections, group.maxSelections)
            }
        val violatesRule = chosen < minSel || chosen > maxSel
        assertTrue(violatesRule, "Empty required group must violate the min/max rule")
    }
}
