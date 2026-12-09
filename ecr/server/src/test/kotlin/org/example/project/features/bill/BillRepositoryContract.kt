package org.example.project.features.bill

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestRows
import org.example.project.db.EcrTestSeeds
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.bill.data.repository.BillRepositoryImpl
import org.example.project.features.bill.domain.models.BillOwnLinks
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.models.BillSearchFilter
import org.example.project.features.bill.domain.models.NewBill
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [BillRepositoryImpl]'s record reads must show on every engine; each call runs in the engine's write
 * transaction. The order case inserts the latest close first and the earliest second, then two bills closed in the same
 * instant, and rewrites the second tie after the inserts. Ordering by id alone, by insert/heap order, or by `end_time`
 * without the id tie-break each gives a different list; only `end_time DESC, id DESC` puts it right.
 */
abstract class BillRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: BillRepositoryImpl

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = BillRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    /** A session on a fresh table and the employee who owns it. */
    private fun sessionAndEmployee(): Pair<Long, UUID> =
        write {
            val driver = engine.driver
            val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee) to employee
        }

    @Test
    fun `findRecord returns every column`() {
        val (session, employee) = sessionAndEmployee()
        val (original, storno, zbon) =
            write {
                val driver = engine.driver
                val original =
                    EcrTestSeeds.bill(
                        driver,
                        session,
                        employee,
                        number = "RE-301102-1",
                        billAmount = "16.9000",
                        paidAmount = "18.9000",
                        tips = "2.0000",
                    )
                val storno =
                    EcrTestSeeds.bill(
                        driver,
                        session,
                        employee,
                        number = "RE-301102-2",
                        billAmount = "-16.9000",
                        paidAmount = "-18.9000",
                        tips = "-2.0000",
                        tipRecipient = "OWNER",
                        endTime = LocalDateTime(2030, 11, 2, 18, 45, 12, 123_456_000),
                    )
                val zbon = EcrTestSeeds.zbon(driver)
                driver.execute(null, "INSERT INTO tse_transaction(id) VALUES (?)", 1) { bindLong(0, 77) }
                driver.execute(null, "INSERT INTO terminals(id) VALUES (?)", 1) { bindLong(0, 5) }
                driver.execute(
                    null,
                    "UPDATE bill SET deleted_bill_id = ?, rebooks_bill_id = ?, storno_reason = ?, deleting_reason = ?, zbon_id = ?, " +
                        "tse_transaction_id = ?, tse_signing_status = ?, is_training = ?, terminal_id = ?, clears_sales_invoice_id = ?, " +
                        "discount_amount = ?, promotion_amount = ? WHERE id = ?",
                    13,
                ) {
                    bindLong(0, original)
                    bindLong(1, original)
                    bindString(2, "ZAHLARTWECHSEL")
                    bindString(3, "Tender changed")
                    bindLong(4, zbon)
                    bindLong(5, 77)
                    bindString(6, "SIGNED")
                    bindBoolean(7, true)
                    bindLong(8, 5)
                    bindLong(9, 4242)
                    bindString(10, "-1.2500")
                    bindString(11, "-0.5000")
                    bindLong(12, storno)
                }
                Triple(original, storno, zbon)
            }

        val expectedOriginal =
            BillRecord(
                id = original,
                billNumber = "RE-301102-1",
                employeeId = employee,
                tipRecipient = TipRecipient.EMPLOYEE,
                tableSessionId = session,
                billAmount = Decimal.parse("16.9000"),
                discountAmount = Decimal.parse("0.0000"),
                promotionAmount = Decimal.parse("0.0000"),
                paidAmount = Decimal.parse("18.9000"),
                tips = Decimal.parse("2.0000"),
                startTime = LocalDateTime(2030, 1, 1, 0, 0),
                endTime = LocalDateTime(2030, 1, 1, 0, 0),
                deletingReason = null,
                deletedBillId = null,
                stornoReason = null,
                rebooksBillId = null,
                zbonId = null,
                tseTransactionId = null,
                tseSigningStatus = TseSigningStatus.PENDING,
                isTraining = false,
                terminalId = null,
                clearsSalesInvoiceId = null,
            )
        val expectedStorno =
            BillRecord(
                id = storno,
                billNumber = "RE-301102-2",
                employeeId = employee,
                tipRecipient = TipRecipient.OWNER,
                tableSessionId = session,
                billAmount = Decimal.parse("-16.9000"),
                discountAmount = Decimal.parse("-1.2500"),
                promotionAmount = Decimal.parse("-0.5000"),
                paidAmount = Decimal.parse("-18.9000"),
                tips = Decimal.parse("-2.0000"),
                startTime = LocalDateTime(2030, 1, 1, 0, 0),
                endTime = LocalDateTime(2030, 11, 2, 18, 45, 12, 123_456_000),
                deletingReason = "Tender changed",
                deletedBillId = original,
                stornoReason = StornoReason.ZAHLARTWECHSEL,
                rebooksBillId = original,
                zbonId = zbon,
                tseTransactionId = 77,
                tseSigningStatus = TseSigningStatus.SIGNED,
                isTraining = true,
                terminalId = 5,
                clearsSalesInvoiceId = 4242,
            )

        val stored = write { repository.findRecord(original) }
        assertEquals(expectedOriginal, stored)
        assertEquals("16.9000", stored!!.billAmount.toPlainString(), "money comes at the column scale")
        assertEquals(expectedStorno, write { repository.findRecord(storno) })
        assertEquals(expectedStorno, write { repository.byNumber("RE-301102-2") })
        assertEquals(listOf(expectedOriginal, expectedStorno), write { repository.byIds(listOf(storno, original + 1000, original, storno)) })
        assertEquals(emptyList(), write { repository.byIds(emptyList()) })
        assertNull(write { repository.findRecord(storno + 1000) })
        assertNull(write { repository.byNumber("RE-301102-9") })
    }

    @Test
    fun `bySession orders by end_time desc, id desc`() {
        val (session, employee) = sessionAndEmployee()
        val (other, _) = sessionAndEmployee()
        val ids =
            write {
                val driver = engine.driver
                // The latest close goes in first, so neither id order nor insert order is the close order.
                val late = EcrTestSeeds.bill(driver, session, employee, endTime = LocalDateTime(2030, 11, 2, 15, 0))
                val early = EcrTestSeeds.bill(driver, session, employee, endTime = LocalDateTime(2030, 11, 2, 9, 0))
                val tieFirst = EcrTestSeeds.bill(driver, session, employee, endTime = LocalDateTime(2030, 11, 2, 12, 0))
                val tieSecond = EcrTestSeeds.bill(driver, session, employee, endTime = LocalDateTime(2030, 11, 2, 12, 0))
                EcrTestSeeds.bill(driver, other, employee)
                // Rewrites the second tie, so on PostgreSQL its row moves to the end of the heap and a scan keeps
                // tieFirst ahead of it: only the id tie-break puts tieSecond first.
                driver.execute(null, "UPDATE bill SET deleting_reason = ? WHERE id = ?", 2) {
                    bindString(0, "touched")
                    bindLong(1, tieSecond)
                }
                listOf(late, tieSecond, tieFirst, early)
            }

        assertEquals(ids, write { repository.bySession(session).map { it.id } })
        assertEquals(emptyList(), write { repository.bySession(session + other + 1000) })
    }

    /** A bill on [session] by [employee] closed at minute [minute] of a fixed hour, paid [paid]; returns its id. */
    private fun billAt(
        session: Long,
        employee: UUID,
        minute: Int,
        paid: String = "10.0000",
    ): Long = EcrTestSeeds.bill(engine.driver, session, employee, paidAmount = paid, billAmount = paid, endTime = LocalDateTime(2030, 11, 2, 12, minute))

    @Test
    fun `search compares amounts numerically and pages across the bound`() {
        val (session, employee) = sessionAndEmployee()
        // As text 9.5000 sorts after 10.0000 and 100.0000 before 10.5000: a text comparison keeps the 9.50 bill.
        val ids =
            write {
                listOf("9.5000", "10.0000", "10.5000", "100.0000", "10.0000").mapIndexed { minute, paid -> billAt(session, employee, minute, paid) }
            }
        val (b950, b1000, b1050, b100, b1000Late) = ids

        val bounded = BillSearchFilter(minAmount = BigDecimal("10.00"), maxAmount = BigDecimal("10.50"))
        assertEquals(listOf(b1000Late, b1050, b1000), write { repository.search(bounded).map { it.id } })
        assertEquals(listOf(b1050), write { repository.search(bounded.copy(offset = 1, limit = 1)).map { it.id } })
        assertEquals(listOf(b1000), write { repository.search(bounded.copy(offset = 2, limit = 5)).map { it.id } })
        assertEquals(emptyList(), write { repository.search(bounded.copy(offset = 3)) })
        assertEquals(
            listOf(b100, b1050),
            write { repository.search(BillSearchFilter(minAmount = BigDecimal("10.0001"), maxAmount = BigDecimal("100"))).map { it.id } },
        )
        assertEquals(listOf(b950), write { repository.search(BillSearchFilter(maxAmount = BigDecimal("9.99"))).map { it.id } })
        assertEquals(listOf(b1000Late, b100, b1050, b1000, b950), write { repository.search(BillSearchFilter()).map { it.id } })
    }

    @Test
    fun `search applies every filter in SQL and pages in SQL`() {
        val (session, employee) = sessionAndEmployee()
        val (otherSession, otherEmployee) = sessionAndEmployee()
        val ids =
            write {
                val driver = engine.driver
                val plain = billAt(session, employee, 10)
                val training = billAt(session, employee, 11)
                val deleted = billAt(session, employee, 12)
                val owner = EcrTestSeeds.bill(driver, otherSession, otherEmployee, tipRecipient = "OWNER", endTime = LocalDateTime(2030, 11, 2, 12, 13))
                val early = billAt(session, employee, 1)
                driver.execute(null, "UPDATE bill SET is_training = ? WHERE id = ?", 2) {
                    bindBoolean(0, true)
                    bindLong(1, training)
                }
                driver.execute(null, "UPDATE bill SET deleting_reason = ? WHERE id = ?", 2) {
                    bindString(0, "reversed")
                    bindLong(1, deleted)
                }
                listOf(plain, training, deleted, owner, early)
            }
        val (plain, training, deleted, owner, early) = ids

        fun found(filter: BillSearchFilter) = write { repository.search(filter).map { it.id } }

        assertEquals(listOf(owner, plain, early), found(BillSearchFilter()))
        assertEquals(listOf(owner, deleted, plain, early), found(BillSearchFilter(includeDeleted = true)))
        assertEquals(listOf(owner, training, plain, early), found(BillSearchFilter(includeTraining = true)))
        assertEquals(listOf(plain, early), found(BillSearchFilter(employeeId = employee)))
        assertEquals(listOf(owner), found(BillSearchFilter(tableSessionId = otherSession)))
        assertEquals(listOf(owner), found(BillSearchFilter(tipRecipient = TipRecipient.OWNER)))
        val window = BillSearchFilter(start = LocalDateTime(2030, 11, 2, 12, 10), end = LocalDateTime(2030, 11, 2, 12, 12), includeDeleted = true)
        assertEquals(listOf(deleted, plain), found(window), "both ends of the window are inclusive")
        assertEquals(listOf(plain), found(BillSearchFilter(offset = 1, limit = 1)))
        assertEquals(listOf(plain, early), found(BillSearchFilter(offset = 1)))
    }

    @Test
    fun `byTseTransactionNumber finds the one bill signed under that number`() {
        val (session, employee) = sessionAndEmployee()
        val (signed, _) =
            write {
                val driver = engine.driver
                val signed = billAt(session, employee, 1)
                val twinA = billAt(session, employee, 2)
                val twinB = billAt(session, employee, 3)
                for ((tx, number) in listOf(71L to 4711L, 72L to 4712L, 73L to 4712L)) {
                    driver.execute(null, "INSERT INTO tse_transaction(id, transaction_number) VALUES (?, ?)", 2) {
                        bindLong(0, tx)
                        bindLong(1, number)
                    }
                }
                for ((bill, tx) in listOf(signed to 71L, twinA to 72L, twinB to 73L)) {
                    driver.execute(null, "UPDATE bill SET tse_transaction_id = ? WHERE id = ?", 2) {
                        bindLong(0, tx)
                        bindLong(1, bill)
                    }
                }
                signed to twinA
            }

        assertEquals(signed, write { repository.byTseTransactionNumber(4711) }?.id)
        assertNull(write { repository.byTseTransactionNumber(4712) }, "two TSEs used the number: no single bill")
        assertNull(write { repository.byTseTransactionNumber(4713) })
    }

    @Test
    fun `ownLinks, reversalsOf, rebookedByOf and numbersOf match the foreign keys`() {
        val (session, employee) = sessionAndEmployee()
        val (original, storno, rebook, plain) =
            write {
                val driver = engine.driver
                val original = EcrTestSeeds.bill(driver, session, employee, number = "RE-L-1")
                val storno = EcrTestSeeds.bill(driver, session, employee, number = "RE-L-2")
                val rebook = EcrTestSeeds.bill(driver, session, employee, number = "RE-L-3")
                val plain = EcrTestSeeds.bill(driver, session, employee, number = "RE-L-4")
                driver.execute(null, "UPDATE bill SET deleting_reason = ? WHERE id = ?", 2) {
                    bindString(0, "RE-L-2 : wrong tender")
                    bindLong(1, original)
                }
                driver.execute(null, "UPDATE bill SET deleted_bill_id = ?, deleting_reason = ?, storno_reason = ? WHERE id = ?", 4) {
                    bindLong(0, original)
                    bindString(1, "wrong tender")
                    bindString(2, "ZAHLARTWECHSEL")
                    bindLong(3, storno)
                }
                driver.execute(null, "UPDATE bill SET rebooks_bill_id = ?, clears_sales_invoice_id = ? WHERE id = ?", 3) {
                    bindLong(0, original)
                    bindLong(1, 4242)
                    bindLong(2, rebook)
                }
                listOf(original, storno, rebook, plain)
            }
        val all = listOf(plain, rebook, storno, original, original + 1000)

        assertEquals(
            listOf(
                BillOwnLinks(original, null, null, null, "RE-L-2 : wrong tender", null),
                BillOwnLinks(storno, original, null, null, "wrong tender", StornoReason.ZAHLARTWECHSEL),
                BillOwnLinks(rebook, null, original, 4242, null, null),
                BillOwnLinks(plain, null, null, null, null, null),
            ),
            write { repository.ownLinks(all) },
        )
        assertEquals(mapOf(original to BillDto.BillLinkDto(storno, "RE-L-2")), write { repository.reversalsOf(all) })
        assertEquals(mapOf(original to BillDto.BillLinkDto(rebook, "RE-L-3")), write { repository.rebookedByOf(all) })
        assertEquals(mapOf(original to "RE-L-1", plain to "RE-L-4"), write { repository.numbersOf(listOf(plain, original, original + 1000)) })
        assertEquals(emptyList(), write { repository.ownLinks(emptyList()) })
        assertEquals(emptyMap(), write { repository.reversalsOf(emptyList()) })
        assertEquals(emptyMap(), write { repository.rebookedByOf(emptyList()) })
        assertEquals(emptyMap(), write { repository.numbersOf(emptyList()) })
    }

    @Test
    fun `batched reads split their IN lists into chunks of 500`() {
        val (session, employee) = sessionAndEmployee()
        val (first, second) = write { billAt(session, employee, 1) to billAt(session, employee, 2) }
        val queries = AtomicInteger()
        val counting = BillRepositoryImpl(countingQueries(queries))
        // 1,003 distinct ids (the two bills and 1,001 that exist nowhere, one of them twice): three chunks.
        val ids = listOf(second, first) + (1L..1001L).map { second + 1000 + it } + (second + 1001)

        fun queriesFor(read: () -> Any): Int {
            queries.set(0)
            write { read() }
            return queries.get()
        }
        assertEquals(3, queriesFor { counting.byIds(ids) })
        assertEquals(listOf(first, second), write { counting.byIds(ids).map { it.id } }, "ordered by id across chunks")
        assertEquals(3, queriesFor { counting.ownLinks(ids) })
        assertEquals(listOf(first, second), write { counting.ownLinks(ids).map { it.id } })
        assertEquals(3, queriesFor { counting.numbersOf(ids) })
        assertEquals(setOf(first, second), write { counting.numbersOf(ids).keys })
        assertEquals(3, queriesFor { counting.reversalsOf(ids) })
        assertEquals(3, queriesFor { counting.rebookedByOf(ids) })
        assertEquals(0, queriesFor { counting.byIds(emptyList()) })
    }

    /** [engine] with a driver that counts the queries it runs into [count]. */
    private fun countingQueries(count: AtomicInteger): DatabaseEngine {
        val real = engine.driver
        val driver =
            object : SqlDriver by real {
                override fun <R> executeQuery(
                    identifier: Int?,
                    sql: String,
                    mapper: (SqlCursor) -> QueryResult<R>,
                    parameters: Int,
                    binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<R> {
                    count.incrementAndGet()
                    return real.executeQuery(identifier, sql, mapper, parameters, binders)
                }
            }
        return object : DatabaseEngine by engine {
            override val driver: SqlDriver = driver
        }
    }

    private fun newBill(
        session: Long,
        employee: UUID,
        number: String,
    ) = NewBill(
        billNumber = number,
        employeeId = employee,
        tipRecipient = TipRecipient.OWNER,
        tableSessionId = session,
        billAmount = Decimal.parse("16.9"),
        discountAmount = Decimal.parse("1.25"),
        promotionAmount = Decimal.parse("0.5"),
        paidAmount = Decimal.parse("17.4"),
        tips = Decimal.parse("1"),
        startTime = LocalDateTime(2030, 11, 4, 18, 0),
        endTime = LocalDateTime(2030, 11, 4, 19, 30, 5, 123_456_000),
        isTraining = true,
        terminalId = null,
    )

    @Test
    fun `insert then findRecord reads every field`() {
        val (session, employee) = sessionAndEmployee()
        val original = write { EcrTestSeeds.bill(engine.driver, session, employee, number = "RE-301104-1") }
        write { engine.driver.execute(null, "INSERT INTO terminals(id) VALUES (?)", 1) { bindLong(0, 9) } }

        val id =
            write {
                repository.insert(
                    newBill(session, employee, "RE-301104-2").copy(
                        terminalId = 9,
                        deletedBillId = original,
                        deletingReason = "wrong table",
                        stornoReason = StornoReason.ZAHLARTWECHSEL,
                    ),
                )
            }

        assertEquals(
            BillRecord(
                id = id,
                billNumber = "RE-301104-2",
                employeeId = employee,
                tipRecipient = TipRecipient.OWNER,
                tableSessionId = session,
                billAmount = Decimal.parse("16.9000"),
                discountAmount = Decimal.parse("1.2500"),
                promotionAmount = Decimal.parse("0.5000"),
                paidAmount = Decimal.parse("17.4000"),
                tips = Decimal.parse("1.0000"),
                startTime = LocalDateTime(2030, 11, 4, 18, 0),
                endTime = LocalDateTime(2030, 11, 4, 19, 30, 5, 123_456_000),
                deletingReason = "wrong table",
                deletedBillId = original,
                stornoReason = StornoReason.ZAHLARTWECHSEL,
                rebooksBillId = null,
                zbonId = null,
                tseTransactionId = null,
                tseSigningStatus = TseSigningStatus.PENDING,
                isTraining = true,
                terminalId = 9,
                clearsSalesInvoiceId = null,
            ),
            write { repository.findRecord(id) },
        )
        assertEquals("16.9000", write { repository.findRecord(id) }!!.billAmount.toPlainString(), "money at the column scale")
    }

    @Test
    fun `insert writes the cleared sales invoice of a clearing bill, a sale leaves it null`() {
        val (session, employee) = sessionAndEmployee()

        val clearing = write { repository.insert(newBill(session, employee, "RE-301104-3").copy(clearsSalesInvoiceId = 4711)) }
        val sale = write { repository.insert(newBill(session, employee, "RE-301104-4")) }

        assertEquals(4711L, write { repository.findRecord(clearing) }!!.clearsSalesInvoiceId)
        assertEquals(null, write { repository.findRecord(sale) }!!.clearsSalesInvoiceId)
    }

    @Test
    fun `a duplicate bill number is a UNIQUE_VIOLATION`() {
        val (session, employee) = sessionAndEmployee()
        write { repository.insert(newBill(session, employee, "RE-301104-7")) }

        val failure = runCatching { write { repository.insert(newBill(session, employee, "RE-301104-7")) } }.exceptionOrNull()

        assertEquals(DbErrorKind.UNIQUE_VIOLATION, failure?.let { engine.errors.kindOf(it) }, "got $failure")
    }

    @Test
    fun `recordSigning with a null transaction keeps the column`() {
        val (session, employee) = sessionAndEmployee()
        val id = write { repository.insert(newBill(session, employee, "RE-301104-3")) }
        write { engine.driver.execute(null, "INSERT INTO tse_transaction(id) VALUES (?)", 1) { bindLong(0, 88) } }

        assertEquals(true, write { repository.recordSigning(id, 88, TseSigningStatus.SIGNED) })
        assertEquals(88L to TseSigningStatus.SIGNED, write { repository.findRecord(id) }!!.let { it.tseTransactionId to it.tseSigningStatus })

        assertEquals(true, write { repository.recordSigning(id, null, TseSigningStatus.PENDING) })
        assertEquals(88L to TseSigningStatus.PENDING, write { repository.findRecord(id) }!!.let { it.tseTransactionId to it.tseSigningStatus })
        assertEquals(false, write { repository.recordSigning(id + 1000, null, TseSigningStatus.PENDING) }, "no such bill")
    }

    @Test
    fun `setTotals, markReversed and setRebooks write their columns only`() {
        val (session, employee) = sessionAndEmployee()
        val original = write { repository.insert(newBill(session, employee, "RE-301104-4")) }
        val id = write { repository.insert(newBill(session, employee, "RE-301104-5")) }
        val close = LocalDateTime(2030, 11, 4, 20, 0)

        assertEquals(true, write { repository.setTotals(id, Decimal.parse("2"), Decimal.parse("3"), Decimal.parse("11.9"), close) })
        assertEquals(true, write { repository.markReversed(original, "RE-301104-6 : wrong table") })
        assertEquals(true, write { repository.setRebooks(id, original) })

        val bill = write { repository.findRecord(id) }!!
        assertEquals(listOf("2.0000", "3.0000", "11.9000"), listOf(bill.discountAmount, bill.promotionAmount, bill.paidAmount).map { it.toPlainString() })
        assertEquals(close, bill.endTime)
        assertEquals(original, bill.rebooksBillId)
        assertEquals("16.9000", bill.billAmount.toPlainString(), "the bill amount is not a total")
        assertNull(bill.deletingReason)
        assertEquals("RE-301104-6 : wrong table", write { repository.findRecord(original) }!!.deletingReason)
    }

    /**
     * A bill closed at [endTime] with the window predicates' columns set: [status] as its signing status, [training],
     * a Z-Bon when [inZBon] and a `deleting_reason` when [deleted].
     */
    @Suppress("LongParameterList")
    private fun windowBill(
        session: Long,
        employee: UUID,
        endTime: LocalDateTime,
        status: TseSigningStatus = TseSigningStatus.PENDING,
        training: Boolean = false,
        inZBon: Boolean = false,
        deleted: Boolean = false,
    ): Long =
        write {
            val driver = engine.driver
            val id = EcrTestSeeds.bill(driver, session, employee, endTime = endTime)
            val zbon = if (inZBon) EcrTestSeeds.zbon(driver) else null
            driver.execute(null, "UPDATE bill SET tse_signing_status = ?, is_training = ?, zbon_id = ?, deleting_reason = ? WHERE id = ?", 5) {
                bindString(0, status.name)
                bindBoolean(1, training)
                bindLong(2, zbon)
                bindString(3, if (deleted) "RE-301109-9 : Storno" else null)
                bindLong(4, id)
            }
            id
        }

    @Test
    fun `countOpenInWindow excludes Z-Bon'd, deleted and training bills`() {
        val (session, employee) = sessionAndEmployee()
        val start = LocalDateTime(2030, 11, 9, 10, 0)
        val end = LocalDateTime(2030, 11, 9, 12, 0)
        val inside = LocalDateTime(2030, 11, 9, 11, 0)
        windowBill(session, employee, start)
        windowBill(session, employee, inside)
        windowBill(session, employee, inside, inZBon = true)
        windowBill(session, employee, inside, deleted = true)
        windowBill(session, employee, inside, training = true)
        windowBill(session, employee, end)
        windowBill(session, employee, LocalDateTime(2030, 11, 9, 9, 59, 59, 999_999_000))

        assertEquals(2, write { repository.countOpenInWindow(start, end) }, "[start, end): the bill at start and the one inside")
        assertEquals(1, write { repository.countOpenInWindow(end, LocalDateTime(2030, 11, 9, 13, 0)) }, "the bill at end opens the next window")
    }

    @Test
    fun `countUnsignedTseInWindow counts PENDING-FAILED-CANCELLED and not SIGNED-DISABLED-SIMULATION`() {
        val (session, employee) = sessionAndEmployee()
        val start = LocalDateTime(2030, 11, 9, 10, 0)
        val end = LocalDateTime(2030, 11, 9, 12, 0)
        val inside = LocalDateTime(2030, 11, 9, 11, 0)
        TseSigningStatus.entries.forEach { windowBill(session, employee, inside, status = it) }
        windowBill(session, employee, inside, status = TseSigningStatus.PENDING, training = true)
        windowBill(session, employee, start, status = TseSigningStatus.FAILED)
        windowBill(session, employee, end, status = TseSigningStatus.PENDING)
        windowBill(session, employee, inside, status = TseSigningStatus.CANCELLED, inZBon = true, deleted = true)

        val counted = TseSigningStatus.entries - setOf(TseSigningStatus.SIGNED, TseSigningStatus.DISABLED, TseSigningStatus.SIMULATION)
        assertEquals(
            counted.size + 1 + 1,
            write { repository.countUnsignedTseInWindow(start, end) },
            "every status but SIGNED, DISABLED and SIMULATION, the FAILED bill at start, the Z-Bon'd deleted CANCELLED one; " +
                "neither the training bill nor the one at end",
        )
    }

    @Test
    fun `existsClosedBillsBetween is exclusive at both ends`() {
        val (session, employee) = sessionAndEmployee()
        val start = LocalDateTime(2030, 11, 9, 10, 0)
        val end = LocalDateTime(2030, 11, 9, 12, 0)
        windowBill(session, employee, start)
        windowBill(session, employee, end)
        windowBill(session, employee, LocalDateTime(2030, 11, 9, 11, 0), training = true)

        assertEquals(false, write { repository.existsClosedBillsBetween(start, end) }, "bills at both bounds and a training bill")

        windowBill(session, employee, LocalDateTime(2030, 11, 9, 10, 0, 0, 1_000), status = TseSigningStatus.SIGNED, inZBon = true, deleted = true)

        assertEquals(true, write { repository.existsClosedBillsBetween(start, end) }, "a bill just after start, whatever its other columns")
    }

    /** A closed bill on [session] with the TSE columns set by raw SQL. */
    @Suppress("LongParameterList") // the TSE columns a decoy differs in
    private fun signingBill(
        session: Long,
        employee: UUID,
        endTime: LocalDateTime? = null,
        status: TseSigningStatus = TseSigningStatus.PENDING,
        tseTransactionId: Long? = null,
        deletedBillId: Long? = null,
        terminalId: Long? = null,
    ): Long {
        val driver = engine.driver
        val id = EcrTestSeeds.bill(driver, session, employee, endTime = endTime)
        driver.execute(null, "UPDATE bill SET tse_signing_status = ?, tse_transaction_id = ?, deleted_bill_id = ?, terminal_id = ? WHERE id = ?", 5) {
            bindString(0, status.name)
            bindLong(1, tseTransactionId)
            bindLong(2, deletedBillId)
            bindLong(3, terminalId)
            bindLong(4, id)
        }
        return id
    }

    @Test
    fun `stranded pending sales are unsigned forward PENDING bills closed before the cutoff, by id`() {
        val (session, employee) = sessionAndEmployee()
        val cutoff = LocalDateTime(2030, 11, 9, 12, 0)
        val stranded =
            write {
                val driver = engine.driver
                listOf(55L, 66L).forEach { id -> driver.execute(null, "INSERT INTO tse_transaction(id) VALUES (?)", 1) { bindLong(0, id) } }
                val first = signingBill(session, employee, LocalDateTime(2030, 11, 9, 11, 0))
                val second = signingBill(session, employee, LocalDateTime(2030, 11, 9, 9, 0))
                signingBill(session, employee, LocalDateTime(2030, 11, 9, 9, 0), TseSigningStatus.SIGNED, tseTransactionId = 55)
                signingBill(session, employee, LocalDateTime(2030, 11, 9, 9, 0), deletedBillId = first) // a PENDING Storno
                signingBill(session, employee, LocalDateTime(2030, 11, 9, 13, 0)) // closed after the cutoff
                signingBill(session, employee, cutoff) // closed at the cutoff: the bound is strict
                signingBill(session, employee, LocalDateTime(2030, 11, 9, 9, 0), TseSigningStatus.QUEUED)
                signingBill(session, employee, LocalDateTime(2030, 11, 9, 9, 0), tseTransactionId = 66) // PENDING, already linked
                val third = signingBill(session, employee, LocalDateTime(2030, 11, 9, 11, 59, 59, 999_999_000))
                // Rewrites the lowest id, so a PostgreSQL heap scan returns it last.
                driver.execute(null, "UPDATE bill SET tips = tips WHERE id = ?", 1) { bindLong(0, first) }
                listOf(first, second, third)
            }

        assertEquals(stranded, write { repository.strandedPendingSales(cutoff) })
        assertEquals(emptyList(), write { repository.strandedPendingSales(LocalDateTime(2030, 11, 9, 9, 0)) })
    }

    @Test
    fun `pending signing on a terminal`() {
        val (session, employee) = sessionAndEmployee()
        val signedOn5 =
            write {
                val driver = engine.driver
                driver.execute(null, "INSERT INTO tse_transaction(id) VALUES (?)", 1) { bindLong(0, 55) }
                listOf(5L, 6L, 7L).forEach { id -> driver.execute(null, "INSERT INTO terminals(id) VALUES (?)", 1) { bindLong(0, id) } }
                signingBill(session, employee, terminalId = 6)
                signingBill(session, employee) // on no terminal
                signingBill(session, employee, status = TseSigningStatus.QUEUED, terminalId = 7)
                signingBill(session, employee, status = TseSigningStatus.SIGNED, tseTransactionId = 55, terminalId = 5)
            }

        assertEquals(false, write { repository.hasPendingSigningOnTerminal(5) }, "SIGNED only")
        assertEquals(true, write { repository.hasPendingSigningOnTerminal(6) })
        assertEquals(false, write { repository.hasPendingSigningOnTerminal(7) }, "QUEUED is not PENDING")
        assertEquals(false, write { repository.hasPendingSigningOnTerminal(999) })
        write { engine.driver.execute(null, "UPDATE bill SET tse_signing_status = 'PENDING' WHERE id = ?", 1) { bindLong(0, signedOn5) } }
        assertEquals(true, write { repository.hasPendingSigningOnTerminal(5) })
    }

    /** The repository the Z-Bon closing cases run against: the record implementation, unless a leg swaps in another. */
    protected open fun closingRepository(engine: DatabaseEngine): BillRepository = BillRepositoryImpl(engine)

    /** Sets bill [id]'s `start_time`, training flag and Z-Bon. */
    private fun place(
        id: Long,
        start: LocalDateTime,
        training: Boolean = false,
        zBon: Long? = null,
    ) = engine.driver.execute(null, "UPDATE bill SET start_time = ?, is_training = ?, zbon_id = ? WHERE id = ?", 4) {
        bindString(0, LocalDateTimeTextAdapter.encode(start))
        bindBoolean(1, training)
        bindLong(2, zBon)
        bindLong(3, id)
    }

    /** Every column of bill [id] but `zbon_id`, as text. */
    private fun billRow(id: Long) = EcrTestRows.columns(engine.driver, "bill", "id", id, BILL_COLUMNS_BUT_ZBON)

    @Test
    fun `closing unclosedSince is strict on start, keeps training, skips closed bills, by id`() {
        val (session, employee) = sessionAndEmployee()
        val bound = LocalDateTime(2030, 11, 2, 10, 0)
        val ids =
            write {
                val driver = engine.driver
                val zBon = EcrTestSeeds.zbon(driver)
                val bills = (1..6).map { EcrTestSeeds.bill(driver, session, employee) }
                place(bills[0], bound)
                place(bills[1], LocalDateTime(2030, 11, 2, 10, 0, 0, 1_000))
                place(bills[2], LocalDateTime(2030, 11, 2, 12, 0), training = true)
                place(bills[3], LocalDateTime(2030, 11, 2, 9, 0))
                place(bills[4], LocalDateTime(2030, 11, 2, 11, 0), zBon = zBon)
                place(bills[5], LocalDateTime(2030, 11, 2, 15, 0))
                // Rewrites the second bill last, so on PostgreSQL its row moves behind the others in a heap scan.
                driver.execute(null, "UPDATE bill SET tips = ? WHERE id = ?", 2) {
                    bindString(0, "1.0000")
                    bindLong(1, bills[1])
                }
                bills
            }
        val closing = closingRepository(engine)

        val since = write { closing.unclosedSince(bound) }
        assertEquals(listOf(ids[1], ids[2], ids[5]), since.map { it.id }, "strictly after the start, training kept, closed left out")
        assertEquals(write { repository.byIds(listOf(ids[1], ids[2], ids[5])) }, since, "whole records")
        assertEquals(listOf(ids[0], ids[1], ids[2], ids[3], ids[5]), write { closing.unclosedSince(null) }.map { it.id }, "no start: every unclosed bill")
        assertTrue(write { closing.hasUnclosedSince(bound) }, "hasUnclosedSince agrees with unclosedSince")
        assertTrue(write { closing.hasUnclosedSince(null) })
        assertFalse(write { closing.hasUnclosedSince(LocalDateTime(2030, 11, 2, 15, 0)) }, "nothing strictly after the last start")
    }

    @Test
    fun `closing stampZBon writes only zbon_id and only the given ids`() {
        val (session, employee) = sessionAndEmployee()
        val (bills, zBon) = write { (1..3).map { EcrTestSeeds.bill(engine.driver, session, employee) } to EcrTestSeeds.zbon(engine.driver) }
        val before = write { bills.associateWith(::billRow) }
        val closing = closingRepository(engine)

        assertEquals(2, write { closing.stampZBon(listOf(bills[2], bills[0], bills[2], bills[2] + 1000), zBon) })

        write {
            assertEquals(listOf(zBon, null, zBon), bills.map { EcrTestRows.zBonId(engine.driver, "bill", "id", it) })
            bills.forEach { assertEquals(before[it], billRow(it), "bill $it: no other column changed") }
        }
        assertEquals(0, write { closing.stampZBon(emptyList(), zBon) })
    }

    @Test
    fun `closing stampZBon chunks past 500 ids`() {
        val (session, employee) = sessionAndEmployee()
        val (bills, zBon) = write { (1..1_001).map { EcrTestSeeds.bill(engine.driver, session, employee) } to EcrTestSeeds.zbon(engine.driver) }
        val other = write { EcrTestSeeds.bill(engine.driver, session, employee) }

        assertEquals(1_001, write { closingRepository(engine).stampZBon(bills.reversed() + bills.take(3), zBon) })

        assertEquals(1_001L, write { EcrTestRows.countInZBon(engine.driver, "bill", zBon) })
        assertNull(write { EcrTestRows.zBonId(engine.driver, "bill", "id", other) })
    }

    /** The repository the DSFinV-K export cases run against: the record implementation, unless a leg swaps in another. */
    protected open fun exportRepository(engine: DatabaseEngine): BillRepository = BillRepositoryImpl(engine)

    @Test
    fun `export byZBons returns the bills of the given closings by id`() {
        val (session, employee) = sessionAndEmployee()
        val (closings, bills) =
            write {
                val driver = engine.driver
                val closings = (1..3).map { EcrTestSeeds.zbon(driver) }
                val bills = (1..5).map { EcrTestSeeds.bill(driver, session, employee) }
                // 0 and 4 in the second closing, 1 in the first, 2 in none, 3 in the third (not asked for).
                listOf(closings[1], closings[0], null, closings[2], closings[1]).zip(bills).forEach { (zBon, bill) ->
                    driver.execute(null, "UPDATE bill SET zbon_id = ? WHERE id = ?", 2) {
                        bindLong(0, zBon)
                        bindLong(1, bill)
                    }
                }
                // Rewrites the lowest id last, so a PostgreSQL heap scan meets it after the others.
                driver.execute(null, "UPDATE bill SET tips = ? WHERE id = ?", 2) {
                    bindString(0, "1.0000")
                    bindLong(1, bills[0])
                }
                closings to bills
            }

        val found = write { exportRepository(engine).byZBons(listOf(closings[1], closings[0], closings[1], closings[2] + 1000)) }

        assertEquals(listOf(bills[0], bills[1], bills[4]), found.map { it.id })
        assertEquals(write { repository.byIds(listOf(bills[0], bills[1], bills[4])) }, found, "whole records")
        assertEquals(listOf(closings[1], closings[0], closings[1]), found.map { it.zbonId })
        assertEquals(emptyList(), write { exportRepository(engine).byZBons(emptyList()) })
    }

    @Test
    fun `export byZBons chunks past 500 closing ids and keeps id order across chunks`() {
        val (session, employee) = sessionAndEmployee()
        val (closings, bills) =
            write {
                val driver = engine.driver
                val closings = (1..1_001).map { EcrTestSeeds.zbon(driver) }
                val bills = (1..1_001).map { EcrTestSeeds.bill(driver, session, employee) }
                // The first closing holds the last bill: the first chunk's bills are the highest ids.
                bills.zip(closings.reversed()).forEach { (bill, zBon) ->
                    driver.execute(null, "UPDATE bill SET zbon_id = ? WHERE id = ?", 2) {
                        bindLong(0, zBon)
                        bindLong(1, bill)
                    }
                }
                EcrTestSeeds.bill(driver, session, employee)
                closings to bills
            }

        assertEquals(bills, write { exportRepository(engine).byZBons(closings) }.map { it.id })
    }

    private companion object {
        val BILL_COLUMNS_BUT_ZBON =
            listOf(
                "bill_number",
                "employee_id",
                "tip_recipient",
                "table_session",
                "bill_amount",
                "discount_amount",
                "promotion_amount",
                "paid_amount",
                "tips",
                "start_time",
                "end_time",
                "deleting_reason",
                "deleted_bill_id",
                "storno_reason",
                "rebooks_bill_id",
                "tse_transaction_id",
                "tse_signing_status",
                "is_training",
                "terminal_id",
                "clears_sales_invoice_id",
            )
    }
}
