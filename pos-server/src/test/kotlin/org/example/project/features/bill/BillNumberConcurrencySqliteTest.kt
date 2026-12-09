package org.example.project.features.bill

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.toJavaLocalDate
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.features.bill.data.service.BillNumberAllocator
import org.example.project.features.bill.data.service.BillWriteConflict
import org.example.project.features.bill.domain.models.NewBill
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.money.Decimal
import org.example.project.testutils.seed.SqliteDbScope
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.format.DateTimeFormatter
import kotlin.test.assertEquals

/**
 * The SQLite counterpart of [BillNumberConcurrencyPostgresTest]: parallel bills on one installation file get distinct,
 * contiguous numbers, through both caller shapes (the bill's seed-then-draw and accounting's `generatedBillNumber`).
 * SQLite has one writer at a time, so this proves the allocator's counter row stays correct when the writers queue on
 * the engine's lock instead of contending on row locks. No isolation level is requested: SQLite has none to choose.
 */
@DisplayName("Concurrent bill creation yields distinct, contiguous bill numbers on SQLite")
class BillNumberConcurrencySqliteTest {
    private lateinit var db: SqliteDbScope
    private lateinit var numbers: BillNumberAllocator
    private lateinit var repo: BillRepository
    private var sessionId = 0L

    @BeforeEach
    fun startDatabase() {
        db = SqliteDbScope.open()
        numbers = db.seed.repository()
        repo = db.seed.repository()
        sessionId = db.seed.tableWithSession("PAR1").sessionId
    }

    @AfterEach
    fun tearDown() = db.close()

    @Test
    fun `eight parallel bills get eight distinct numbers with no gap`() {
        val writers = 8
        val start = CompletableDeferred<Unit>()

        val issued =
            runBlocking {
                val calls =
                    (1..writers).map { n ->
                        async(Dispatchers.IO) {
                            start.await()
                            if (n % 2 == 0) issueAsAccounting() else issueAsBill(n)
                        }
                    }
                start.complete(Unit)
                withTimeout(120_000) { calls.awaitAll() }
            }

        val today = currentTimeStamp().date.toJavaLocalDate().format(DateTimeFormatter.ofPattern("yyMMdd"))
        assertEquals(writers, issued.toSet().size, "every bill number must be unique: ${issued.sorted()}")
        assertEquals(
            (0 until writers).map { "RE-$today-$it" },
            issued.sortedBy { it.substringAfterLast('-').toLong() },
            "the month's numbers must be contiguous — a hole is an audit question",
        )
        assertEquals(issued.toSet(), db.sql.strings("SELECT bill_number FROM bill").toSet(), "every issued number belongs to a committed bill")
    }

    private suspend fun issueAsBill(n: Int): String =
        BillWriteConflict.retrying("parallel bill $n") {
            numbers.ensureSeeded()
            db.engine.transactor.run(write = true) {
                val number = numbers.next()
                Thread.sleep(20)
                insertBill(number)
                number
            }
        }

    private suspend fun issueAsAccounting(): String =
        try {
            db.engine.transactor.run(write = true) {
                val number = repo.generatedBillNumber()
                Thread.sleep(20)
                insertBill(number)
                number
            }
        } catch (e: Exception) {
            throw BillWriteConflict.toConflictOrNull(e) ?: e
        }

    private fun insertBill(number: String) {
        val session = checkNotNull(db.seed.repository<TableSessionRepository>().findById(sessionId))
        repo.insert(
            NewBill(
                billNumber = number,
                employeeId = session.employeeId,
                tipRecipient = TipRecipient.EMPLOYEE,
                tableSessionId = sessionId,
                billAmount = Decimal.ONE,
                discountAmount = Decimal.ZERO,
                promotionAmount = Decimal.ZERO,
                paidAmount = Decimal.ONE,
                tips = Decimal.ZERO,
                startTime = session.startTime,
                endTime = currentTimeStamp(),
                isTraining = false,
                terminalId = null,
            ),
        )
    }
}
