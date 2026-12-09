package org.example.project.features.order

import org.example.project.core.config.IShopConfigurationManager
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.order.data.service.OrderServiceImpl
import org.example.project.features.order.domain.service.OrderService
import org.example.project.features.printer.domain.service.PrinterService
import org.koin.core.context.GlobalContext

/**
 * The real [OrderServiceImpl] with every dependency from Koin except the sale signing, the printer and the shop
 * configuration, which a test replaces to observe or steer them. Built by reflection over the one constructor,
 * so the tests do not pin its parameter list.
 */
object OrderServiceRig {
    fun orderService(
        signing: SaleSigningGateway = GlobalContext.get().get(),
        printer: PrinterService = GlobalContext.get().get(),
        config: IShopConfigurationManager = GlobalContext.get().get(),
    ): OrderService {
        val koin = GlobalContext.get()
        val constructor = OrderServiceImpl::class.java.constructors.single()
        val arguments =
            constructor.parameterTypes.map { type ->
                when (type) {
                    SaleSigningGateway::class.java -> signing
                    PrinterService::class.java -> printer
                    IShopConfigurationManager::class.java -> config
                    else -> koin.get<Any>(type.kotlin)
                }
            }
        return constructor.newInstance(*arguments.toTypedArray()) as OrderService
    }
}
