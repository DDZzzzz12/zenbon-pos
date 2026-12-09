package org.example.project.testutils.seed.zbon

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.features.bill.domain.service.BillService
import org.example.project.testutils.seed.SeededSession
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.setSessionOwner
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import java.util.UUID

/**
 * One 20.00-style sale the Z-Bon tests close through the app's [BillService] (step 5 S4m): one line of [productId] at
 * [price] and VAT [vatId], billed by [closer] on [deviceId] with [tip], tendered entirely with [tenderId].
 */
data class BilledSale(
    val closer: UUID,
    val productId: Long,
    val vatId: String,
    val tenderId: Long,
    val deviceId: String,
    val tip: String = "0.00",
    val price: String = "20.00",
)

/**
 * [sale] in [session]: the session re-owned by the closer (the H2 tests' `session.employeeId = closer`), one OPEN line
 * (the H2 tests' `OrderItem.new`, same columns), the bill through the app's [BillService], then the session completed
 * and its table freed. Needs Koin running. The bill's id.
 */
fun TestSeed.billAndFree(
    session: SeededSession,
    sale: BilledSale,
): Long {
    setSessionOwner(session.sessionId, sale.closer)
    val itemId = orderItem(session.sessionId, sale.productId, sale.price, sale.vatId)
    val paid = BigDecimal(sale.price).add(BigDecimal(sale.tip)).toPlainString()
    val billId =
        runBlocking {
            GlobalContext
                .get()
                .get<BillService>()
                .createBill(
                    employeeId = sale.closer.toString(),
                    deviceId = sale.deviceId,
                    request =
                        BillDto.CreateBillRequestDto(
                            tableSessionId = session.sessionId,
                            orderItems = listOf(itemId),
                            billAmount = sale.price,
                            tips = sale.tip,
                            payments = listOf(PaymentDto.PaymentRequest(amount = paid, paymentTypeId = sale.tenderId)),
                        ),
                ).billId
        }
    completeAndFree(session)
    return billId
}
