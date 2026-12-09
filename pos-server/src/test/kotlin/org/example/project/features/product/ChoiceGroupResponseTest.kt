package org.example.project.features.product

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.product.ChoiceGroupDto
import org.example.project.features.product.domain.service.ChoiceGroupService
import org.example.project.features.product.domain.service.ProductChoiceGroupService
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.attachChoiceGroup
import org.example.project.testutils.seed.extra
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.koin.core.context.GlobalContext
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Review Focus 3, through the real services on TestDb: a choice group's response lists only the options
 * whose extra is active, by `sort_position` and then option id, each with its placement's stored delta
 * at scale 4 and the extra's linked product; a product carrying the group gets the same list.
 *
 * C and A tie on `sort_position` 1 and C has the lower id, but A is placed first, so only the
 * option-id tie-break puts C before A. B is placed at `sort_position` 0 but its extra is inactive.
 */
@Tag("testdb")
class ChoiceGroupResponseTest {
    private data class Fixture(
        val employeeId: String,
        val productId: Long,
        val linkedProductId: Long,
        val a: Int,
        val b: Int,
        val c: Int,
    )

    private fun TestSeed.seed(): Fixture {
        val manager = manager(employeeNumber = "CGR_MGR", username = "cgr_mgr")
        val category = category(name = "CGR_Cat")
        val product = product(category.id, name = "CGR_Pizza", productNumber = "CGR_P1")
        val linked = product(category.id, name = "CGR_Cola", productNumber = "CGR_P2")
        val c = extra("CGR_C", isActive = true, linkedProductId = linked.id)
        val a = extra("CGR_A", isActive = true)
        val b = extra("CGR_B", isActive = false)
        return Fixture(manager.id.toString(), product.id, linked.id, a, b, c)
    }

    private fun request(f: Fixture) =
        ChoiceGroupDto.CreateChoiceGroupRequestDto(
            name = "CGR_Group",
            minSelections = 0,
            maxSelections = 2,
            options =
                listOf(
                    ChoiceGroupDto.OptionRequestDto(optionId = f.a, priceDelta = "1.5000", sortPosition = 1),
                    ChoiceGroupDto.OptionRequestDto(optionId = f.b, priceDelta = "0.2500", sortPosition = 0),
                    ChoiceGroupDto.OptionRequestDto(optionId = f.c, priceDelta = "0.75", sortPosition = 1),
                ),
        )

    @Test
    fun `options list active extras by sort position then option id with their stored deltas`() =
        testDbApp(
            setupData = { db ->
                val f = db.seed.seed()
                runBlocking {
                    val groups = GlobalContext.get().get<ChoiceGroupService>()
                    val links = GlobalContext.get().get<ProductChoiceGroupService>()

                    val created = groups.create(f.employeeId, request(f))
                    val expected =
                        listOf(
                            ChoiceGroupDto.OptionResponseDto(
                                optionId = f.c,
                                name = "CGR_C",
                                priceDelta = "0.7500",
                                sortPosition = 1,
                                isDefault = false,
                                linkedProductId = f.linkedProductId,
                            ),
                            ChoiceGroupDto.OptionResponseDto(
                                optionId = f.a,
                                name = "CGR_A",
                                priceDelta = "1.5000",
                                sortPosition = 1,
                                isDefault = false,
                                linkedProductId = null,
                            ),
                        )
                    assertEquals(expected, created.options, "create response")

                    val read = groups.getById(created.id)
                    assertEquals(expected, read.options, "getById")
                    assertEquals(created.copy(updatedAt = read.updatedAt), read)

                    db.seed.attachChoiceGroup(f.productId, created.id)
                    val forProduct = links.getForProduct(f.productId)
                    assertEquals(listOf(read), forProduct.groups, "a product carrying the group gets the same response")
                }
            },
        ) { _, _ -> }
}
