package org.example.project.features.pfand

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.pfand.PfandTypeDto
import org.example.project.features.pfand.domain.repository.PfandTypeRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.pfandTypeService
import org.example.project.utils.config.VatMappingUtil
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** On TestDb; the deposit product is read as a record and resolved through the record overload, as the order path does. */
@Tag("testdb")
class DepositVatResolutionTest {
    private lateinit var db: TestDbScope

    @BeforeEach fun setup() {
        db = TestDbScope.open()
        db.seed.shop()
        db.seed.defaultVatRates() // A = 19%, B = 7%
    }

    @AfterEach fun teardown() = db.close()

    @Test
    fun `deposit product resolves to its PfandType vat class regardless of drink rate`() =
        runBlocking {
            val dto =
                db
                    .pfandTypeService()
                    .create(PfandTypeDto.CreatePfandTypeRequestDto("Einweg", "0.25", "A")) // class A = 19%
            db.seed.read {
                val deposit = db.seed.repository<ProductRepository>().findByNumber("PFAND-${dto.id}")!!
                val pfandVatClass =
                    deposit.pfandTypeId?.let {
                        db.seed
                            .repository<PfandTypeRepository>()
                            .findById(it)
                            ?.vatClass
                    }
                val vats = db.seed.repository<VatRepository>()
                val vat = VatMappingUtil.determineDepositVat(pfandVatClass, deposit.productNumber, vats::findById)
                // 19%, not the 7% that a reduced-rate drink would carry.
                assertEquals(0, Decimal.parse("0.1900").compareTo(vat.vatRate))
            }
        }
}
