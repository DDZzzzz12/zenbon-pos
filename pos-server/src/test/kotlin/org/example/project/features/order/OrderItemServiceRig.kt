package org.example.project.features.order

import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.order.data.service.OrderItemServiceImpl
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.features.voucher.domain.service.VoucherLedger
import org.koin.core.context.GlobalContext

/**
 * The real [OrderItemServiceImpl] with every dependency from Koin except the sale signing and the voucher ledger,
 * which a test replaces to observe or steer them. Built by reflection over the one constructor, so the tests do
 * not pin its parameter list.
 */
object OrderItemServiceRig {
    fun orderItemService(
        signing: SaleSigningGateway = GlobalContext.get().get(),
        ledger: VoucherLedger = GlobalContext.get().get(),
    ): OrderItemService {
        val koin = GlobalContext.get()
        val constructor = OrderItemServiceImpl::class.java.constructors.single()
        val arguments =
            constructor.parameterTypes.map { type ->
                when (type) {
                    SaleSigningGateway::class.java -> signing
                    VoucherLedger::class.java -> ledger
                    else -> koin.get<Any>(type.kotlin)
                }
            }
        return constructor.newInstance(*arguments.toTypedArray()) as OrderItemService
    }
}
