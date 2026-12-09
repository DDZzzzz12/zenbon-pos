package org.example.project.features.bill

import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestSeeds
import org.example.project.features.bill.data.repository.BillVatDetailRepositoryImpl
import org.example.project.features.bill.domain.models.BillVatDetailRecord
import org.example.project.features.bill.domain.models.NewBillVatDetail
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Behaviour [BillVatDetailRepositoryImpl] must show on every engine; each call runs in the engine's write transaction.
 * The order case updates the first row after the others are inserted, so on PostgreSQL its row moves behind them in a
 * heap scan and only the ORDER BY can put the list right.
 */
abstract class BillVatDetailRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: BillVatDetailRepositoryImpl

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = BillVatDetailRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    @Test
    fun `byBill joins the rate and orders by id`() {
        val seeded =
            write {
                val driver = engine.driver
                val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
                val session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee)
                EcrTestSeeds.vat(driver, "A", rate = "0.1900")
                EcrTestSeeds.vat(driver, "B", rate = "0.0700")
                val bill = EcrTestSeeds.bill(driver, session, employee)
                val other = EcrTestSeeds.bill(driver, session, employee)
                val empty = EcrTestSeeds.bill(driver, session, employee)
                val first = EcrTestSeeds.vatDetail(driver, bill, "A", total = "18.3500", net = "15.4202", vat = "2.9298")
                val second = EcrTestSeeds.vatDetail(driver, bill, "B", total = "10.9100", net = "10.1963", vat = "0.7137")
                val foreign = EcrTestSeeds.vatDetail(driver, other, "A", total = "-5.0000", net = "-4.2017", vat = "-0.7983")
                // Moves the first row behind the others in a PostgreSQL heap scan.
                driver.execute(null, "UPDATE bill_vat_detail SET total_amount = total_amount WHERE id = ?", 1) { bindLong(0, first) }
                Seeded(bill, other, empty, first, second, foreign)
            }
        val (bill, other, empty, first, second, foreign) = seeded

        val expected =
            listOf(
                BillVatDetailRecord(first, bill, "A", Decimal.parse("0.1900"), Decimal.parse("2.9298"), Decimal.parse("15.4202"), Decimal.parse("18.3500")),
                BillVatDetailRecord(second, bill, "B", Decimal.parse("0.0700"), Decimal.parse("0.7137"), Decimal.parse("10.1963"), Decimal.parse("10.9100")),
            )
        val otherRows =
            listOf(
                BillVatDetailRecord(foreign, other, "A", Decimal.parse("0.1900"), Decimal.parse("-0.7983"), Decimal.parse("-4.2017"), Decimal.parse("-5.0000")),
            )

        val rows = write { repository.byBill(bill) }
        assertEquals(expected, rows)
        assertEquals("18.3500", rows.first().totalAmount.toPlainString(), "money comes at the column scale")
        assertEquals("0.1900", rows.first().vatRate.toPlainString(), "the rate is the stored fraction")
        assertEquals(emptyList(), write { repository.byBill(empty) })
        assertEquals(mapOf(bill to expected, other to otherRows, empty to emptyList()), write { repository.byBills(listOf(empty, other, bill)) })
        assertEquals(emptyMap(), write { repository.byBills(emptyList()) })
    }

    private data class Seeded(
        val bill: Long,
        val other: Long,
        val empty: Long,
        val first: Long,
        val second: Long,
        val foreign: Long,
    )

    @Test
    fun `insertAll writes the rows in their order at the column scale`() {
        val bill =
            write {
                val driver = engine.driver
                val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
                val session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee)
                EcrTestSeeds.vat(driver, "A", rate = "0.1900")
                EcrTestSeeds.vat(driver, "B", rate = "0.0700")
                EcrTestSeeds.bill(driver, session, employee)
            }

        write {
            repository.insertAll(
                listOf(
                    NewBillVatDetail(bill, "B", Decimal.parse("0.71"), Decimal.parse("10.2"), Decimal.parse("10.91")),
                    NewBillVatDetail(bill, "A", Decimal.parse("2.93"), Decimal.parse("15.42"), Decimal.parse("18.35")),
                ),
            )
            repository.insertAll(emptyList())
        }

        val rows = write { repository.byBill(bill) }
        assertEquals(listOf("B", "A"), rows.map { it.vatId }, "inserted in their order")
        assertEquals(
            listOf(listOf("0.7100", "10.2000", "10.9100"), listOf("2.9300", "15.4200", "18.3500")),
            rows.map { row -> listOf(row.vatAmount, row.netAmount, row.totalAmount).map { it.toPlainString() } },
        )
    }
}
