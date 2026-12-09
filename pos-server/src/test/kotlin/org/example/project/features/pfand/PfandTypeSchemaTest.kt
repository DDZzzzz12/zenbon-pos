package org.example.project.features.pfand

import org.example.project.features.pfand.domain.repository.PfandTypeRepository
import org.example.project.features.product.domain.models.ProductChange
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** On TestDb: the type is written by `PfandTypeRepository`, the link by `ProductRepository.update`. */
@Tag("testdb")
class PfandTypeSchemaTest {
    private lateinit var db: TestDbScope

    @BeforeEach fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach fun teardown() = db.close()

    @Test
    fun `pfand type persists and a product can link to it`() {
        val cat = db.seed.category("Drinks")
        val cola = db.seed.product(cat.id, productNumber = "COLA")
        val water = db.seed.product(cat.id, productNumber = "WATER")

        val type = db.seed.write { db.seed.repository<PfandTypeRepository>().create("Einweg 0,25", Decimal.parse("0.2500"), "A") }
        db.seed.write { db.seed.repository<ProductRepository>().update(cola.id, cola.withPfandType(type.id)) }

        val products = db.seed.repository<ProductRepository>()
        assertEquals(type.id, db.seed.read { products.findById(cola.id) }!!.pfandTypeId)
        assertNull(db.seed.read { products.findById(water.id) }!!.pfandTypeId)
    }

    private fun ProductRecord.withPfandType(pfandTypeId: Long) =
        ProductChange(
            productNumber = productNumber,
            name = name,
            enName = enName,
            chName = chName,
            description = description,
            price = price,
            categoryId = categoryId,
            productType = productType,
            isActive = isActive,
            allowCustomPrice = allowCustomPrice,
            imageUrl = imageUrl,
            pfandTypeId = pfandTypeId,
        )
}
