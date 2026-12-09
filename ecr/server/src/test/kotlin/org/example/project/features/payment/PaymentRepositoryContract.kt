package org.example.project.features.payment

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestSeeds
import org.example.project.features.bill.domain.models.NewPayment
import org.example.project.features.payment.data.repository.PaymentRepositoryImpl
import org.example.project.features.payment.domain.models.PaymentRecord
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Behaviour [PaymentRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. The
 * order cases update the first row after the others are inserted, so on PostgreSQL its row moves behind them in a heap
 * scan and only the ORDER BY can put the list right.
 */
abstract class PaymentRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: PaymentRepositoryImpl

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = PaymentRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    /** A sale, its Storno Beleg and a third bill, all on one session, and a cash, a card and a voucher payment type. */
    private class Seeded(
        val sale: Long,
        val storno: Long,
        val other: Long,
        val cash: Long,
        val card: Long,
        val voucher: Long,
    )

    private fun seed(): Seeded =
        write {
            val driver = engine.driver
            val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            val session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee)
            Seeded(
                sale = EcrTestSeeds.bill(driver, session, employee),
                storno = EcrTestSeeds.bill(driver, session, employee),
                other = EcrTestSeeds.bill(driver, session, employee),
                cash = EcrTestSeeds.paymentType(driver, name = "Bar", isCash = true),
                card = EcrTestSeeds.paymentType(driver, name = "EC", isCash = false),
                voucher = EcrTestSeeds.paymentType(driver, name = "Gutschein", isCash = false, isVoucher = true),
            )
        }

    @Test
    fun `byBill joins the type flags`() {
        val s = seed()
        val (cashPayment, cardPayment, voucherPayment) =
            write {
                val driver = engine.driver
                driver.execute(null, "UPDATE payment_type SET en_name = ?, ch_name = ? WHERE id = ?", 3) {
                    bindString(0, "Cash")
                    bindString(1, "现金")
                    bindLong(2, s.cash)
                }
                val cash = EcrTestSeeds.payment(driver, s.sale, s.cash, amount = "20.0000", currency = "CHF")
                val card = EcrTestSeeds.payment(driver, s.sale, s.card, amount = "9.2600", currency = "CHF")
                val voucher = EcrTestSeeds.payment(driver, s.other, s.voucher, amount = "10.0000")
                driver.execute(
                    null,
                    "UPDATE payment SET creates_receivable = ?, transaction_id = ?, payment_time = ? WHERE id = ?",
                    4,
                ) {
                    bindBoolean(0, true)
                    bindString(1, "TX-1")
                    bindString(2, "2030-11-02T18:45:12.123456")
                    bindLong(3, cash)
                }
                Triple(cash, card, voucher)
            }

        val expected =
            listOf(
                PaymentRecord(
                    id = cashPayment,
                    billId = s.sale,
                    paymentTypeId = s.cash,
                    paymentTypeName = "Bar",
                    paymentTypeEn = "Cash",
                    paymentTypeCh = "现金",
                    isVoucher = false,
                    isCash = true,
                    amount = Decimal.parse("20.0000"),
                    paymentStatus = PaymentStatus.COMPLETED,
                    paymentTime = LocalDateTime(2030, 11, 2, 18, 45, 12, 123_456_000),
                    refundedBillId = null,
                    refundTime = null,
                    currency = "CHF",
                    createsReceivable = true,
                    transactionId = "TX-1",
                ),
                PaymentRecord(
                    id = cardPayment,
                    billId = s.sale,
                    paymentTypeId = s.card,
                    paymentTypeName = "EC",
                    paymentTypeEn = null,
                    paymentTypeCh = null,
                    isVoucher = false,
                    isCash = false,
                    amount = Decimal.parse("9.2600"),
                    paymentStatus = PaymentStatus.COMPLETED,
                    paymentTime = LocalDateTime(2030, 1, 1, 0, 0),
                    refundedBillId = null,
                    refundTime = null,
                    currency = "CHF",
                    createsReceivable = false,
                    transactionId = null,
                ),
            )
        val rows = write { repository.byBill(s.sale) }
        assertEquals(expected, rows)
        assertEquals("9.2600", rows[1].amount.toPlainString(), "money comes at the column scale")

        val voucherRows = write { repository.byBill(s.other) }
        assertEquals(listOf(voucherPayment), voucherRows.map { it.id })
        assertEquals(true to false, voucherRows.single().let { it.isVoucher to it.isCash })
        assertEquals(emptyList(), write { repository.byBill(s.storno) })
        assertEquals(
            mapOf(s.storno to emptyList(), s.other to voucherRows, s.sale to expected),
            write { repository.byBills(listOf(s.storno, s.other, s.sale)) },
        )
        assertEquals(emptyMap(), write { repository.byBills(emptyList()) })
    }

    @Test
    fun `refundsOf finds by refunded_bill_id`() {
        val s = seed()
        val (first, second) =
            write {
                val driver = engine.driver
                val first = EcrTestSeeds.payment(driver, s.sale, s.cash, amount = "20.0000", status = "REFUNDED", refundedBillId = s.storno)
                val second = EcrTestSeeds.payment(driver, s.sale, s.card, amount = "9.2600", status = "REFUNDED", refundedBillId = s.storno)
                EcrTestSeeds.payment(driver, s.sale, s.card, amount = "1.0000")
                driver.execute(null, "UPDATE payment SET refund_time = ? WHERE id = ?", 2) {
                    bindString(0, "2030-11-03T08:00:00.000000")
                    bindLong(1, first)
                }
                first to second
            }

        val refunds = write { repository.refundsOf(listOf(s.storno, s.other)) }

        assertEquals(setOf(s.storno, s.other), refunds.keys)
        assertEquals(emptyList(), refunds.getValue(s.other))
        val rows = refunds.getValue(s.storno)
        assertEquals(listOf(first, second), rows.map { it.id }, "by id")
        assertEquals(listOf(s.sale, s.sale), rows.map { it.billId }, "a refund stays on the bill it was paid on")
        assertEquals(listOf(s.storno, s.storno), rows.map { it.refundedBillId })
        assertEquals(listOf(PaymentStatus.REFUNDED, PaymentStatus.REFUNDED), rows.map { it.paymentStatus })
        assertEquals(LocalDateTime(2030, 11, 3, 8, 0), rows.first().refundTime)
        assertEquals(emptyMap(), write { repository.refundsOf(emptyList()) })
        assertEquals(mapOf(s.sale to emptyList()), write { repository.refundsOf(listOf(s.sale)) }, "the sale itself refunded nothing")
    }

    @Test
    fun `billIdsOf names each payment's bill, chunked past 500 ids`() {
        val s = seed()
        val (onSale, onOther, many) =
            write {
                val driver = engine.driver
                val onSale = EcrTestSeeds.payment(driver, s.sale, s.cash)
                val onOther = EcrTestSeeds.payment(driver, s.other, s.voucher)
                val many = (1..501).map { EcrTestSeeds.payment(driver, s.storno, s.card) }
                Triple(onSale, onOther, many)
            }
        val unknown = many.max() + 1_000

        val bills = write { repository.billIdsOf(listOf(onOther, onSale, onOther, unknown) + many) }

        assertEquals(503, bills.size, "each known payment once; the unknown id has no key")
        assertEquals(s.sale, bills.getValue(onSale))
        assertEquals(s.other, bills.getValue(onOther))
        assertEquals(setOf(s.storno), many.map { bills.getValue(it) }.toSet())
        assertNull(bills[unknown])
        assertEquals(emptyMap(), write { repository.billIdsOf(emptyList()) })
    }

    @Test
    fun `refund touches only the named payments`() {
        val s = seed()
        val (named, untouched) =
            write {
                val driver = engine.driver
                val a = EcrTestSeeds.payment(driver, s.sale, s.cash, amount = "5.0000")
                val b = EcrTestSeeds.payment(driver, s.sale, s.card, amount = "4.0000")
                val c = EcrTestSeeds.payment(driver, s.sale, s.card, amount = "1.0000")
                listOf(a, b) to c
            }
        val at = LocalDateTime(2030, 11, 4, 9, 30, 15, 250_000_000)

        val changed = write { repository.refund(named, s.storno, at) }

        assertEquals(2, changed)
        val rows = write { repository.byBill(s.sale) }.associateBy { it.id }
        named.forEach { id ->
            val row = rows.getValue(id)
            assertEquals(PaymentStatus.REFUNDED, row.paymentStatus)
            assertEquals(s.storno, row.refundedBillId)
            assertEquals(at, row.refundTime)
        }
        val other = rows.getValue(untouched)
        assertEquals(PaymentStatus.COMPLETED, other.paymentStatus)
        assertNull(other.refundedBillId)
        assertNull(other.refundTime)
        assertEquals(0, write { repository.refund(emptyList(), s.storno, at) })
    }

    @Test
    fun `insert then byBill reads every field`() {
        val s = seed()
        val paidAt = LocalDateTime(2030, 11, 4, 12, 0, 1, 500_000)
        val id =
            write {
                repository.insert(
                    NewPayment(
                        billId = s.other,
                        paymentTypeId = s.card,
                        amount = Decimal.parse("16.90"),
                        status = PaymentStatus.COMPLETED,
                        paymentTime = paidAt,
                        currency = "EUR",
                        createsReceivable = true,
                    ),
                )
            }

        val row = write { repository.byBill(s.other) }.single { it.id == id }
        assertEquals(Decimal.parse("16.9000"), row.amount)
        assertEquals(s.card, row.paymentTypeId)
        assertEquals(PaymentStatus.COMPLETED, row.paymentStatus)
        assertEquals(paidAt, row.paymentTime)
        assertEquals("EUR", row.currency)
        assertEquals(true, row.createsReceivable)
        assertNull(row.refundedBillId)
    }
}
