package org.example.project.features.voucher

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.db.Transactor
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.features.voucher.data.service.VoucherNumberTracker
import org.example.project.features.voucher.domain.service.VoucherService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.config.VatMappingUtil
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A counter voucher sale signs its Beleg (TSE) in `BillService.createBill` and only then inserts the voucher
 * row. Once the bill is signed the sale has happened, so the row must follow even when the caller is
 * cancelled at that moment (the till's request going away); a failed bill must end the virtual VOUCHER
 * session, insert nothing and give the voucher number back. The line keeps the VAT class the shop's mapping
 * gives a VOUCHER article, and the sale writes one `CREATE_VOUCHER` audit row.
 *
 * Each case runs the real service on TestDb with a [BillService] decorator around the real one.
 */
@Tag("testdb")
@DisplayName("Counter voucher sale around the signed bill")
class CounterVoucherSaleAfterSigningTest {
    @AfterEach
    fun resetTrackers() {
        BillNumberTracker.clearAll()
        VoucherNumberTracker.clearAll()
    }

    private fun counterSale(
        fixture: VoucherSaleFixture.Seeded,
        value: String = "20.00",
    ) = VoucherDto.CreateVoucherRequestDto(sessionId = null, originalValue = value, paymentTypeId = fixture.cashPaymentTypeId)

    /** The voucher numbers the attached counter lines name in their side notes ("VOUCHER: <n>"). */
    private fun TestDbScope.soldNumbers(): List<String> =
        sql.strings("SELECT side_notes FROM t_order_item ORDER BY id").mapNotNull { it?.takeIf { n -> n.startsWith("VOUCHER: ") }?.removePrefix("VOUCHER: ") }

    /** The one order line: its id and session. */
    private fun TestDbScope.line(): Map<String, Any?> = sql.rows("SELECT id, table_session_id FROM t_order_item").single()

    /** Every voucher row: number and order line. */
    private fun TestDbScope.vouchers(): List<Map<String, Any?>> = sql.rows("SELECT voucher_number, order_item_id FROM voucher ORDER BY id")

    private fun TestDbScope.billCount(sessionId: Any?): Long = sql.long("SELECT count(*) FROM bill WHERE table_session = ?", sessionId)

    /** The CREATE_VOUCHER audit rows: entity name and id, oldest first. */
    private fun TestDbScope.createVoucherAudit(): List<Map<String, Any?>> =
        sql.rows("SELECT entity_name, entity_id FROM transaction_audit_log WHERE operation = 'CREATE_VOUCHER' ORDER BY id")

    @Test
    fun `the voucher row is inserted although the caller is cancelled after the bill`() =
        testDbApp(
            setupData = { db ->
                val fixture = VoucherSaleFixture.seed(db.seed)
                val real = GlobalContext.get().get<BillService>()
                var caller: Job? = null
                val cancelAfterSigning =
                    object : BillService by real {
                        override suspend fun createBill(
                            employeeId: String,
                            deviceId: String,
                            request: BillDto.CreateBillRequestDto,
                        ): BillDto.BillResponseDto {
                            val bill = real.createBill(employeeId, deviceId, request)
                            checkNotNull(caller).cancel()
                            return bill
                        }
                    }
                val service = VoucherSaleFixture.voucherService(bills = cancelAfterSigning)

                var outcome = "none"
                runBlocking {
                    val sale =
                        async(Dispatchers.IO) {
                            caller = currentCoroutineContext().job
                            try {
                                service.createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, counterSale(fixture), emptySet())
                                outcome = "returned"
                            } catch (e: CancellationException) {
                                outcome = "cancelled"
                                throw e
                            }
                        }
                    assertFailsWith<CancellationException>("the caller's cancellation must reach it, not be swallowed") { sale.await() }
                    assertTrue(sale.isCancelled, "the sale's job must end cancelled; the service $outcome")
                }

                val number = db.soldNumbers().single()
                val line = db.line()
                val vouchers = db.vouchers()
                assertEquals(1, vouchers.size, "a signed counter sale must keep its voucher row, cancelled or not")
                assertEquals(number, vouchers.single()["voucher_number"])
                assertEquals(line.long("id"), vouchers.single().longOrNull("order_item_id"))
                assertEquals(1L, db.billCount(line.longOrNull("table_session_id")), "the bill was signed before the cancellation")
                // The sale succeeded: its one audit row is the success row naming the voucher, not a FAILED one.
                assertEquals(listOf<Any?>(number), db.createVoucherAudit().map { it["entity_name"] })
            },
        ) { _, _ -> }

    @Test
    fun `the voucher row is inserted when the caller is cancelled during signing`() =
        testDbApp(
            setupData = { db ->
                val fixture = VoucherSaleFixture.seed(db.seed)
                val real = GlobalContext.get().get<BillService>()
                var caller: Job? = null
                // createBill commits the bill, then signs and re-reads it; a cancellation there throws out of
                // createBill with the bill already committed. Simulated by throwing after the real call.
                val cancelledWhileSigning =
                    object : BillService by real {
                        override suspend fun createBill(
                            employeeId: String,
                            deviceId: String,
                            request: BillDto.CreateBillRequestDto,
                        ): BillDto.BillResponseDto {
                            real.createBill(employeeId, deviceId, request)
                            checkNotNull(caller).cancel()
                            throw CancellationException("cancelled while the TSE was signing")
                        }
                    }
                val service = VoucherSaleFixture.voucherService(bills = cancelledWhileSigning)

                runBlocking {
                    val sale =
                        async(Dispatchers.IO) {
                            caller = currentCoroutineContext().job
                            service.createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, counterSale(fixture), emptySet())
                        }
                    assertFailsWith<CancellationException> { sale.await() }
                }

                db.assertCommittedBillKeptItsVoucher(db.soldNumbers().single())
            },
        ) { _, _ -> }

    @Test
    fun `a bill that committed before createBill failed still gets its voucher row`() =
        testDbApp(
            setupData = { db ->
                val fixture = VoucherSaleFixture.seed(db.seed)
                val real = GlobalContext.get().get<BillService>()
                val failsAfterCommit =
                    object : BillService by real {
                        override suspend fun createBill(
                            employeeId: String,
                            deviceId: String,
                            request: BillDto.CreateBillRequestDto,
                        ): BillDto.BillResponseDto {
                            real.createBill(employeeId, deviceId, request)
                            throw IllegalStateException("re-read failed")
                        }
                    }

                val failure =
                    runBlocking {
                        runCatching {
                            VoucherSaleFixture
                                .voucherService(bills = failsAfterCommit)
                                .createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, counterSale(fixture), emptySet())
                        }.exceptionOrNull()
                    }
                assertTrue(failure is IllegalStateException && failure.message == "re-read failed", "the failure is rethrown; got $failure")

                db.assertCommittedBillKeptItsVoucher(db.soldNumbers().single())
            },
        ) { _, _ -> }

    /** One voucher row for [number] on the paid line, the bill present, and the session not ended as a failed sale. */
    private fun TestDbScope.assertCommittedBillKeptItsVoucher(number: String) {
        val line = line()
        assertEquals(1L, billCount(line.longOrNull("table_session_id")), "the bill committed")
        val vouchers = vouchers()
        assertEquals(1, vouchers.size, "a committed, signed bill must keep its voucher row")
        assertEquals(number, vouchers.single()["voucher_number"])
        assertEquals(line.long("id"), vouchers.single().longOrNull("order_item_id"))
        val note = sql.string("SELECT note FROM table_session WHERE table_session_id = ?", line["table_session_id"])
        assertTrue(note != "Counter voucher sale failed", "a paid sale's session must not be ended as failed")
    }

    @Test
    fun `a failing bill ends the session and inserts no voucher`() =
        testDbApp(
            setupData = { db ->
                val fixture = VoucherSaleFixture.seed(db.seed)
                val real = GlobalContext.get().get<BillService>()
                val refusing =
                    object : BillService by real {
                        override suspend fun createBill(
                            employeeId: String,
                            deviceId: String,
                            request: BillDto.CreateBillRequestDto,
                        ): BillDto.BillResponseDto = throw IllegalStateException("bill refused")
                    }

                val failure =
                    runBlocking {
                        runCatching {
                            VoucherSaleFixture
                                .voucherService(bills = refusing)
                                .createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, counterSale(fixture), emptySet())
                        }.exceptionOrNull()
                    }
                assertTrue(failure is IllegalStateException && failure.message == "bill refused", "the bill's failure is rethrown; got $failure")

                val failedNumber = db.soldNumbers().single()
                assertEquals(0L, db.sql.long("SELECT count(*) FROM voucher"), "a sale whose bill failed must insert no voucher")
                val session =
                    db.sql
                        .rows(
                            "SELECT s.completed, s.note, t.table_status, t.current_table_session_id FROM table_session s " +
                                "JOIN r_table t ON t.table_id = s.table_id WHERE s.table_session_id = ?",
                            db.line()["table_session_id"],
                        ).single()
                assertTrue(session.bool("completed"), "the virtual VOUCHER session must be ended")
                assertEquals("Counter voucher sale failed", session["note"])
                assertEquals(TableStatus.FREE.name, session["table_status"], "the VOUCHER table is freed with its session")
                assertNull(session["current_table_session_id"], "the VOUCHER table points at no session")

                val next =
                    runBlocking {
                        VoucherSaleFixture
                            .voucherService()
                            .createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, counterSale(fixture), emptySet())
                    }
                assertEquals(failedNumber, next.voucherNumber, "the failed sale's number must be released and handed out again")
            },
        ) { _, _ -> }

    @Test
    fun `the voucher line keeps today's VAT class and the sale writes one CREATE_VOUCHER audit row`() =
        testDbApp(
            setupData = { db ->
                val fixture = VoucherSaleFixture.seed(db.seed)
                val service: VoucherService = VoucherSaleFixture.voucherService()

                val sold =
                    runBlocking { service.createVoucher(fixture.employeeId, VoucherSaleFixture.DEVICE_ID, counterSale(fixture), emptySet()) }

                val vatMapping = runBlocking { ShopConfigurationManager.getVatMapping() }
                val vats: VatRepository = GlobalContext.get().get()
                val expectedVat =
                    runBlocking {
                        GlobalContext.get().get<Transactor>().run {
                            VatMappingUtil.determineVat(ProductType.VOUCHER, false, false, vatMapping, vats::findById).id
                        }
                    }
                val lineVat = db.sql.string("SELECT vat_id FROM t_order_item")
                assertEquals(expectedVat, lineVat, "the voucher line's VAT class must not move")
                assertEquals("C", lineVat, "the default mapping gives a VOUCHER article the 0 % class")
                val audit = db.createVoucherAudit()
                assertEquals(1, audit.size, "one CREATE_VOUCHER row per sale, and no failure row")
                assertEquals(sold.voucherNumber, audit.single()["entity_name"])
                assertEquals(sold.id.toString(), audit.single()["entity_id"])
            },
        ) { _, _ -> }
}
