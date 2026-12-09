package org.example.project.features.salesinvoice

import org.example.project.features.salesinvoice.domain.service.BillInvoiceSource
import org.example.project.features.salesinvoice.domain.service.toInvoiceSeller
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@Tag("testdb")
class BillInvoiceSourceImplTest {
    @Test
    fun `an unknown bill yields null rather than an exception`() {
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            db.seed.read {
                assertNull(GlobalContext.get().get<BillInvoiceSource>().gather(999_999L))
            }
        }
    }

    @Test
    fun `the seller block is snapshotted from shop_info`() {
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            db.seed.read {
                val shop = assertNotNull(GlobalContext.get().get<ShopInfoRepository>().first())
                val seller = shop.toInvoiceSeller()

                assertEquals(shop.ustIdNr, seller.vatId)
                assertEquals(shop.shopCity, seller.city)
                assertEquals(shop.zipCode.toString(), seller.zip, "zip_code is an integer column")
                assertEquals(shop.shopCountry, seller.country)
            }
        }
    }
}
