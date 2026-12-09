package org.example.project.testutils.seed.zbon

import org.example.project.testutils.seed.SeededSession
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestSeed
import java.util.UUID

/**
 * The "paid day" several Z-Bon tests copied from `ZBonEmployeeTipLineTest.setupTippedDay` (step 5 S4m): a shop, an
 * `admin` (`<prefix>_ADM`), a MANAGER closer (by default `<prefix>_MGR`/`<prefix lower>_mgr`), VAT A/B, a cash tender
 * `Cash_<prefix>`, a 20.00 product `<prefix>_P` and a fiscal registered terminal `TERM-<prefix>` on [deviceId]; then one
 * 20.00 item on table `<prefix>1` sold by the closer with the given tip, tendered entirely in cash ([billAndFree]).
 *
 * Needs Koin running (the bill goes through the app's `BillService`).
 */
class ZBonPaidDay(
    private val seed: TestSeed,
    private val deviceId: String,
    private val prefix: String,
) {
    lateinit var closer: UUID
        private set
    lateinit var session: SeededSession
        private set
    var billId: Long = 0L
        private set

    fun seed(
        tips: String = "0.00",
        closerNumber: String = "${prefix}_MGR",
        closerUsername: String = "${prefix.lowercase()}_mgr",
    ): ZBonPaidDay {
        seed.shop()
        seed.admin(employeeNumber = "${prefix}_ADM", username = "admin")
        closer = seed.manager(employeeNumber = closerNumber, username = closerUsername).id
        val vat19 = seed.defaultVatRates().first()
        val cash = seed.paymentType("Cash_$prefix", isCash = true)
        session = seed.tableWithSession("${prefix}1")
        val category = seed.category("$prefix Cat")
        val product = seed.product(category.id, "$prefix Product", "${prefix}_P", "20.0000")
        SeededTippedDay.fiscalTerminal(seed, deviceId = deviceId, clientId = "TERM-$prefix")
        billId = seed.billAndFree(session, BilledSale(closer, product.id, vat19, cash.id, deviceId, tip = tips))
        return this
    }
}
