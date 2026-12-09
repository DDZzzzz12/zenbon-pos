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
 * The Storno under concurrency, through the real services of the app ([BillSettleRaces.twoStornosOfOneBill]): two
 * Stornos of one bill, re-opening its session or not (`restoreSession`), book one reverse bill, refund its payments and
 * restore its voucher once, and refuse the other caller with 409 `BILL_ALREADY_DELETED`.
 * [BillSettlePostgresConcurrencyTest] runs the same race with the TSE signing and the printer stood in for.
 *
 * Originally written for H2; on TestDb (step 5 S4e) the callers hold real parallel Postgres connections.
 */
@Tag("testdb")
@DisplayName("Storno under concurrency")
class StornoConcurrencyTest {
    private val deviceId = "storno-race-device"

    @AfterEach
    fun reset() = BillNumberTracker.clearAll()

    private fun races(db: TestDbScope): BillSettleRaces {
        val manager = db.seed.manager(employeeNumber = "SCT_MGR", username = "sct_mgr")
        db.seed.defaultVatRates()
        db.seed.fiscalTerminal(deviceId, "TERM-SCT")
        val cash = db.seed.paymentType("SCT_Cash")
        val category = db.seed.category("SCT_Cat")
        val product = db.seed.product(category.id, "SCT_Prod", "SCT_P", "10.0000")
        val koin = GlobalContext.get()
        return BillSettleRaces(db, koin.get(), koin.get(), manager.id.toString(), deviceId, cash.id, product.id)
    }

    @Test
    fun `two Stornos of one bill`() = testDbApp(setupData = { races(it).twoStornosOfOneBill() }) { _, _ -> }

    @Test
    fun `two plain Stornos of one bill`() = testDbApp(setupData = { races(it).twoStornosOfOneBill(restoreSession = false) }) { _, _ -> }
}
