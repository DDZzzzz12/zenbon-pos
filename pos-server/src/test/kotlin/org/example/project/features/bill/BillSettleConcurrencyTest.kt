package org.example.project.features.bill

import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext

/**
 * Bill settlement under concurrency, through the real services of the app ([BillSettleRaces]): two bills of the same
 * lines, a bill racing an order on its table, and two first bills of a month. [BillSettlePostgresConcurrencyTest] runs
 * the same races with the TSE signing and the printer stood in for.
 *
 * Originally written for H2; on TestDb (step 5 S4e) the callers hold real parallel Postgres connections.
 */
@Tag("testdb")
@DisplayName("Bill settlement under concurrency")
class BillSettleConcurrencyTest {
    private val deviceId = "bill-settle-device"

    @AfterEach
    fun reset() = BillNumberTracker.clearAll()

    private fun races(db: TestDbScope): BillSettleRaces {
        val manager = db.seed.manager(employeeNumber = "BSC_MGR", username = "bsc_mgr")
        db.seed.defaultVatRates()
        db.seed.fiscalTerminal(deviceId, "TERM-BSC")
        val cash = db.seed.paymentType("BSC_Cash")
        val category = db.seed.category("BSC_Cat")
        val product = db.seed.product(category.id, "BSC_Prod", "BSC_P", "10.0000")
        val koin = GlobalContext.get()
        return BillSettleRaces(db, koin.get(), koin.get(), manager.id.toString(), deviceId, cash.id, product.id)
    }

    @Test
    fun `two bills on the same items`() = testDbApp(setupData = { races(it).twoBillsOnTheSameItems() }) { _, _ -> }

    @Test
    fun `a bill racing an order on the table`() = testDbApp(setupData = { races(it).aBillRacingAnOrderOnTheTable() }) { _, _ -> }

    @Test
    fun `two first bills of a month`() = testDbApp(setupData = { races(it).twoFirstBillsOfAMonth() }) { _, _ -> }
}
