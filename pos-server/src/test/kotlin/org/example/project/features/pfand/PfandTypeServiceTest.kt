package org.example.project.features.pfand

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.pfand.PfandTypeDto
import org.example.project.features.pfand.data.service.PfandTypeServiceImpl
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.fiscal.pfandTypeService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/** On TestDb; the backing products are read with plain SQL. */
@Tag("testdb")
class PfandTypeServiceTest {
    private lateinit var db: TestDbScope
    private lateinit var service: PfandTypeServiceImpl

    @BeforeEach fun setup() {
        db = TestDbScope.open()
        db.seed.shop()
        db.seed.defaultVatRates() // seeds classes A + B only (no C)
        service = db.pfandTypeService()
    }

    @AfterEach fun teardown() = db.close()

    /** The deposit (or return) backing product of type [typeId], with its category's name; null when there is none. */
    private fun backing(
        deposit: Boolean,
        typeId: Long,
    ): Map<String, Any?>? =
        db.sql
            .rows(
                "SELECT p.product_number, p.price, p.pfand_type_id, p.is_deposit, p.is_deposit_return, p.is_active, c.name AS category_name " +
                    "FROM product p JOIN product_category c ON c.id = p.category_id " +
                    "WHERE p.pfand_type_id = ? AND " + (if (deposit) "p.is_deposit = TRUE" else "p.is_deposit_return = TRUE") +
                    " ORDER BY p.id",
                typeId,
            ).firstOrNull()

    private fun price(row: Map<String, Any?>): BigDecimal = row.decimal("price")

    @Test fun `create seeds two priced backing products in PFAND category`() =
        runBlocking {
            val dto = service.create(PfandTypeDto.CreatePfandTypeRequestDto("Einweg 0,25", "0.25", "A"))
            val dep = backing(true, dto.id)!!
            val ret = backing(false, dto.id)!!
            assertEquals("PFAND-${dto.id}", dep["product_number"])
            assertEquals("LEERGUT-${dto.id}", ret["product_number"])
            assertEquals(0, BigDecimal("0.25").compareTo(price(dep)))
            assertEquals(0, BigDecimal("0.25").compareTo(price(ret)))
            assertEquals("PFAND", dep["category_name"])
            assertNotNull(dep["pfand_type_id"])
            assertNotNull(ret["pfand_type_id"])
            assertTrue(dep.bool("is_deposit"))
            assertTrue(ret.bool("is_deposit_return"))
        }

    @Test fun `create response carries the deposit value at the column scale`() =
        runBlocking {
            val dto = service.create(PfandTypeDto.CreatePfandTypeRequestDto("Einweg 0,25", "0.25", "A"))
            assertEquals("0.2500", dto.depositValue)
        }

    @Test fun `update reprices both backing products`() =
        runBlocking {
            val dto = service.create(PfandTypeDto.CreatePfandTypeRequestDto("T", "0.25", "A"))
            service.update(dto.id, PfandTypeDto.UpdatePfandTypeRequestDto("T", "0.15", "A", true))
            assertEquals(0, BigDecimal("0.15").compareTo(price(backing(true, dto.id)!!)))
            assertEquals(0, BigDecimal("0.15").compareTo(price(backing(false, dto.id)!!)))
        }

    @Test fun `deactivate deactivates both backing products`() =
        runBlocking {
            val dto = service.create(PfandTypeDto.CreatePfandTypeRequestDto("T", "0.25", "A"))
            service.deactivate(dto.id)
            assertFalse(backing(true, dto.id)!!.bool("is_active"))
            assertFalse(backing(false, dto.id)!!.bool("is_active"))
        }

    @Test fun `vat class with no Vat row is rejected`() =
        runBlocking {
            // class "C" is NOT seeded by defaultVatRates (only A + B)
            assertFailsWith<PosException> {
                service.create(PfandTypeDto.CreatePfandTypeRequestDto("T", "0.25", "C"))
            }
            Unit
        }
}
