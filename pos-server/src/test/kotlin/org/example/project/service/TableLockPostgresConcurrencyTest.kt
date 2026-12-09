package org.example.project.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.order.ItemTransferHistoryDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.services.currentSessionId
import org.example.project.testutils.seed.services.rTableService
import org.example.project.testutils.seed.services.selectTableForUpdate
import org.example.project.testutils.seed.services.tableSessionLifecycle
import org.example.project.testutils.seed.services.tableStatus
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The `r_table` row lock on real PostgreSQL, on TestDb (step 5 S4l; was `postgresTest` through the Exposed bridge
 * over an Exposed-built schema): the engine's transactor, the fresh-install baseline.
 *
 * Each lock case runs two READ COMMITTED transactions: A takes a lock and holds its transaction open for
 * 300 ms, B starts once A holds it. B's lock must return only after A's block ended (its commit begins
 * there). The plain `SELECT ... FOR UPDATE` is the form the fiscal Z-Bon's lock had (an Exposed `forUpdate()` on
 * H2), so a Z-Bon closing and a table open exclude each other in both directions. The transfer cases are
 * [TableTransferRaces], as in [TableTransferConcurrencyTest].
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TableLockPostgresConcurrencyTest {
    private lateinit var db: TestDbScope
    private val tables by lazy { db.seed.repository<RTableRepository>() }
    private val lifecycle by lazy { db.tableSessionLifecycle() }
    private val employees by lazy { db.seed.repository<EmployeeRepository>() }

    /** The open path never reaches the item service. */
    private val unusedOrderItemService =
        object : OrderItemService {
            override suspend fun getItemForTableSession(
                sessionId: Long,
                itemStatus: String?,
            ) = emptyList<OrderItemDto.OrderItemResponseDto>()

            override suspend fun cancelOrderItems(
                item: List<Long>,
                employeeId: String,
                deviceId: String,
                reason: String?,
                sourceTableId: Long,
            ): OrderItemDto.OrderItemOperationResultDto = error("not used")

            override suspend fun transferOrderItems(
                item: List<Long>,
                employeeId: String,
                deviceId: String,
                targetTableId: Long,
                currentTableId: Long,
                reason: String?,
                ownerBasisEmployeeId: String,
            ): OrderItemDto.OrderItemOperationResultDto = error("not used")

            override suspend fun getCancellations(
                startDate: String,
                endDate: String,
            ) = emptyList<OrderItemDto.CancellationResponseDto>()

            override suspend fun getTransferHistory(tableSessionId: Long) = emptyList<ItemTransferHistoryDto.ItemTransferHistoryResponseDto>()

            override suspend fun getTransfers(
                startDate: String,
                endDate: String,
            ) = emptyList<ItemTransferHistoryDto.ItemTransferHistoryResponseDto>()
        }

    private val service by lazy { db.rTableService(unusedOrderItemService) }

    private lateinit var employee: UUID
    private lateinit var manager: EmployeeRecord

    @BeforeAll
    fun startDatabase() {
        db = TestDbScope.open()
        stopKoin()
        // ShopConfigurationManager reads the shop and its configuration through the repository layer.
        startKoin { modules(serializationModule, reposModuleOn { db.engine }) }
        db.seed.shop()
        manager = db.seed.manager(employeeNumber = "TLP_MGR", username = "tlp_mgr")
        employee = manager.id
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    @AfterAll
    fun stopDatabase() {
        stopKoin()
        db.close()
    }

    /**
     * A runs [lockA] and keeps its transaction open for 300 ms; B, once A holds its lock, runs [lockB]. Returns
     * (the instant A's block ended and its commit began, the instant B's lock returned, B's result).
     */
    private fun <T> race(
        lockA: () -> Unit,
        lockB: () -> T,
    ): Triple<Long, Long, T> {
        val aLocked = CountDownLatch(1)
        return runBlocking {
            val a =
                async(Dispatchers.IO) {
                    db.engine.transactor.run(write = true) {
                        lockA()
                        aLocked.countDown()
                        Thread.sleep(HOLD_MILLIS)
                        System.nanoTime()
                    }
                }
            val b =
                async(Dispatchers.IO) {
                    check(aLocked.await(10, TimeUnit.SECONDS)) { "A never locked" }
                    db.engine.transactor.run(write = true) {
                        val result = lockB()
                        System.nanoTime() to result
                    }
                }
            val (bReturned, result) = b.await()
            Triple(a.await(), bReturned, result)
        }
    }

    private fun selectForUpdate(tableId: Long) {
        check(db.selectTableForUpdate(tableId))
    }

    private fun lockRow(tableId: Long) {
        check(tables.lockRow(tableId))
    }

    @Test
    fun `two concurrent opens of one free table share one session`() {
        val tableId = db.seed.table(tableNumber = "TLP_OPEN").id
        val start = CountDownLatch(1)

        val (first, second) =
            runBlocking {
                val a = async(Dispatchers.IO) { start.await().let { service.getOrCreateSessionByTableId(tableId, employee.toString()).id } }
                val b = async(Dispatchers.IO) { start.await().let { service.getOrCreateSessionByTableId(tableId, employee.toString()).id } }
                start.countDown()
                a.await() to b.await()
            }

        assertEquals(first, second, "both opens must return the one session")
        val opened = db.sql.longs("SELECT table_session_id FROM table_session WHERE table_id = ?", tableId)
        assertEquals(listOf(first), opened, "exactly one table_session row")
        assertEquals(first, db.currentSessionId(tableId))
        assertEquals(TableStatus.OCCUPIED.name, db.tableStatus(tableId))
    }

    @Test
    fun `lockRow blocks behind a SELECT FOR UPDATE and vice versa`() {
        val tableId = db.seed.table(tableNumber = "TLP_ZBON").id

        val (forUpdateCommitting, lockRowReturned) = race({ selectForUpdate(tableId) }, { lockRow(tableId) })
        assertTrue(lockRowReturned >= forUpdateCommitting, "lockRow returned while a FOR UPDATE held the row")

        val (lockRowCommitting, forUpdateReturned) = race({ lockRow(tableId) }, { selectForUpdate(tableId) })
        assertTrue(forUpdateReturned >= lockRowCommitting, "FOR UPDATE returned while lockRow held the row")
    }

    @Test
    fun `lockRow on another table does not wait`() {
        val first = db.seed.table(tableNumber = "TLP_A").id
        val second = db.seed.table(tableNumber = "TLP_B").id

        val (aCommitting, bReturned) = race({ lockRow(first) }, { lockRow(second) })

        assertTrue(bReturned < aCommitting, "B waited for A although they locked different tables")
    }

    @Test
    fun `the second opener sees OCCUPIED after the lock`() {
        val tableId = db.seed.table(tableNumber = "TLP_SEEN").id
        var opened = 0L

        val (aCommitting, bReturned, seen) =
            race(
                lockA = {
                    check(tables.lockRow(tableId))
                    val table = checkNotNull(tables.findById(tableId))
                    opened =
                        lifecycle
                            .getOrCreate(table, checkNotNull(employees.getEmployeeById(employee)))
                            .second.id
                },
                lockB = {
                    check(tables.lockRow(tableId))
                    val table = checkNotNull(tables.findById(tableId))
                    table.tableStatus to table.currentSession?.id
                },
            )

        assertTrue(bReturned >= aCommitting, "B read the table before A's open committed")
        assertEquals(TableStatus.OCCUPIED to opened, seen)
    }

    @Test
    fun `two transfers of one occupied table to two free tables`() {
        val races = TableTransferRaces(service, manager, db)
        repeat(TRANSFER_ITERATIONS) { races.twoTransfersOfOneOccupiedTable("PX1_$it") }
    }

    @Test
    fun `a transfer to a free table racing an open of that table`() {
        val races = TableTransferRaces(service, manager, db)
        repeat(TRANSFER_ITERATIONS) { races.transferToFreeTableRacingItsOpen("PX2_$it") }
    }

    private companion object {
        const val HOLD_MILLIS = 300L
        const val TRANSFER_ITERATIONS = 20
    }
}
