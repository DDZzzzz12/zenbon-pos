package org.example.project.features.voucher

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.order.domain.service.OrderService
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.voucher.data.service.VoucherServiceImpl
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.voucher.domain.service.VoucherLedger
import org.example.project.features.voucher.domain.service.VoucherService
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.terminal
import org.koin.core.context.GlobalContext

/**
 * What a voucher sale needs on a TestDb database (through [TestSeed]; the app's Koin must be running on it): an admin
 * seller, the VAT classes (with the 0 % class `C` the default mapping gives a VOUCHER article), a cash tender, the
 * paired terminal, the virtual VOUCHER table, the `VOU` article and the voucher feature switched on.
 * `CounterVoucherSaleTest` and `VoucherBalanceAfterBridgedWriteTest` build the same rows with their own names.
 */
object VoucherSaleFixture {
    const val DEVICE_ID = "voucher-sale-device"

    data class Seeded(
        val employeeId: String,
        val cashPaymentTypeId: Long,
    )

    fun seed(seed: TestSeed): Seeded {
        val admin = seed.admin(employeeNumber = "VS_ADM", username = "vs_adm")
        seed.defaultVatRates()
        seed.vat("C", "Zero", "0.0000")
        val cash = seed.paymentType("Cash_VS", isCash = true)
        // Named "VOUCHER": the provisioning that enabling the feature runs looks the article up by this category.
        val category = seed.category("VOUCHER")
        seed.terminal(DEVICE_ID, "TERM-VOUCHER-SALE")
        seed.table("VOUCHER", seats = 0, locationTypeId = WellKnownLocationTypes.VOUCHER)
        seed.product(category.id, name = "Gutschein", productNumber = "VOU", price = "0.0000", productType = ProductType.VOUCHER)
        enableVoucherFeature(seed)
        return Seeded(admin.id.toString(), cash.id)
    }

    /** Stores `VOUCHER_CONFIG.enabled = true` (its provisioning contributor included) and refreshes the process-wide configuration cache. */
    fun enableVoucherFeature(seed: TestSeed) {
        val shop = seed.shop()
        seed.setting(shop.shopId, ConfigKey.VOUCHER_CONFIG, VOUCHER_ON)
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    /** `VOUCHER_CONFIG` switched on, as a JSON string (a Map would be stored as its `toString()`). */
    const val VOUCHER_ON =
        """{"enabled":true,"sources":[{"type":"INTERNAL","name":"Internal System Vouchers",""" +
            """"enabled":true,"description":"POS vouchers"}]}"""

    /**
     * The real [VoucherServiceImpl], every dependency from Koin except the given [bills], [vouchers], [orders] and [ledger]. Built by
     * reflection over the one constructor, so the test does not pin its parameter list.
     */
    fun voucherService(
        bills: BillService = GlobalContext.get().get(),
        vouchers: VoucherRepository = GlobalContext.get().get(),
        orders: OrderService = GlobalContext.get().get(),
        ledger: VoucherLedger = GlobalContext.get().get(),
    ): VoucherService {
        val koin = GlobalContext.get()
        val constructor = VoucherServiceImpl::class.java.constructors.single()
        val arguments =
            constructor.parameterTypes.map { type ->
                when (type) {
                    BillService::class.java -> bills
                    VoucherRepository::class.java -> vouchers
                    OrderService::class.java -> orders
                    VoucherLedger::class.java -> ledger
                    else -> koin.get<Any>(type.kotlin)
                }
            }
        return constructor.newInstance(*arguments.toTypedArray()) as VoucherService
    }
}
