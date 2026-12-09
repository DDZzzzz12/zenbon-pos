package org.example.project.service

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.order.ItemTransferHistoryDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.openSession
import org.example.project.testutils.seed.services.rTableService
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Integration test for [RTableServiceImpl]'s open-amount enrichment on every table read.
 *
 * Verifies the per-table open amount aggregation: SUM(finalPrice) of order items
 * whose itemStatus == OPEN on the table's current session; null when free or <= 0. On TestDb.
 */
@Tag("testdb")
class RTableServiceOpenAmountTest {
    /** Minimal stub — getAllTables never calls OrderItemService methods. */
    private val stubOrderItemService =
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
            ) = OrderItemDto.OrderItemOperationResultDto(
                affectedItemsCount = 0,
                processedItemIds = emptyList(),
                operationType = "CANCEL",
                message = "stub",
            )

            override suspend fun transferOrderItems(
                item: List<Long>,
                employeeId: String,
                deviceId: String,
                targetTableId: Long,
                currentTableId: Long,
                reason: String?,
                ownerBasisEmployeeId: String,
            ) = OrderItemDto.OrderItemOperationResultDto(
                affectedItemsCount = 0,
                processedItemIds = emptyList(),
                operationType = "TRANSFER",
                message = "stub",
            )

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

    private lateinit var db: TestDbScope
    private val service by lazy { db.rTableService(stubOrderItemService) }

    /** Table ids of the three fixture tables, seeded by [seed]. */
    private data class Fixture(
        val freeTableId: Long,
        val occupiedTableId: Long,
        val paidOnlyTableId: Long,
    )

    /**
     * Occupied table: OPEN 10.00 + 5.50, PAID 3.00, CANCELLED 2.00 -> 15.50.
     * Paid-only table: single PAID item 7.00 -> null. Free table: no session -> null.
     */
    private fun seed(): Fixture {
        val employee = db.seed.cashier(employeeNumber = "OA_EMP", username = "oa_emp")
        val category = db.seed.category(name = "OA_Cat")
        val product = db.seed.product(category.id, name = "OA_Prod", productNumber = "OA_P")
        val vat = db.seed.defaultVatRates().first()

        val freeTableId = db.seed.table(tableNumber = "OA_FREE").id
        val occupiedTableId = db.seed.table(tableNumber = "OA_OCC").id
        val paidOnlyTableId = db.seed.table(tableNumber = "OA_PAID").id

        // Occupied table: OPEN 10.00 + 5.50, PAID 3.00, CANCELLED 2.00 -> 15.50
        val occupiedSession = db.seed.openSession(occupiedTableId, employee.id)
        db.seed.orderItem(occupiedSession, product.id, "10.00", vat, ItemStatus.OPEN)
        db.seed.orderItem(occupiedSession, product.id, "5.50", vat, ItemStatus.OPEN)
        db.seed.orderItem(occupiedSession, product.id, "3.00", vat, ItemStatus.PAID)
        db.seed.orderItem(occupiedSession, product.id, "2.00", vat, ItemStatus.CANCELLED)

        // Paid-only table: single PAID item 7.00 -> null
        val paidSession = db.seed.openSession(paidOnlyTableId, employee.id)
        db.seed.orderItem(paidSession, product.id, "7.00", vat, ItemStatus.PAID)
        return Fixture(freeTableId, occupiedTableId, paidOnlyTableId)
    }

    @Test
    fun `getAllTables computes openAmount per table`() {
        testDbApp(
            setupData = {
                db = it
                val (freeTableId, occupiedTableId, paidOnlyTableId) = seed()
                runBlocking {
                    val result =
                        service.getAllTables(
                            limit = null,
                            offset = null,
                            status = null,
                            locationTypeId = null,
                            includeInactive = false,
                        )

                    val free = result.tables.first { it.id == freeTableId }
                    val occupied = result.tables.first { it.id == occupiedTableId }
                    val paidOnly = result.tables.first { it.id == paidOnlyTableId }

                    assertNull(free.openAmount, "free table has no session -> null")
                    assertEquals("15.50", occupied.openAmount, "sums only OPEN items (PAID and CANCELLED excluded)")
                    assertNull(paidOnly.openAmount, "PAID-only table -> null")
                }
            },
        ) { _, _ -> }
    }

    /**
     * e2e backlog: `GET /api/tables/{id}` answered `openAmount: null` for a table the list showed
     * with a balance — the single reads skipped the computation. Every read must agree with the list.
     */
    @Test
    fun `single-table and filtered reads carry the same openAmount as the list`() {
        testDbApp(
            setupData = {
                db = it
                val (freeTableId, occupiedTableId, paidOnlyTableId) = seed()
                runBlocking {
                    assertEquals("15.50", service.getTableById(occupiedTableId).openAmount, "getTableById")
                    assertNull(service.getTableById(freeTableId).openAmount, "free table by id -> null")
                    assertNull(service.getTableById(paidOnlyTableId).openAmount, "PAID-only table by id -> null")

                    val occupiedStatus = TableStatus.valueOf(service.getTableById(occupiedTableId).tableStatus)
                    val byStatus =
                        service
                            .getAllTables(limit = null, offset = null, status = occupiedStatus)
                            .tables
                            .first { it.id == occupiedTableId }
                    assertEquals("15.50", byStatus.openAmount, "getAllTables filtered by status")

                    val searched = service.searchTables("OA_OCC", 10, false).tables.first { it.id == occupiedTableId }
                    assertEquals("15.50", searched.openAmount, "searchTables")
                }
            },
        ) { _, _ -> }
    }

    /**
     * A table [number] with an open session holding one line per [lines] entry (final price, status); returns
     * the table id. Each call needs its own [number] and [employeeNumber].
     */
    private fun tableWithLines(
        number: String,
        employeeNumber: String,
        vararg lines: Pair<String, ItemStatus>,
    ): Long {
        val employee = db.seed.cashier(employeeNumber = employeeNumber, username = employeeNumber.lowercase())
        val category = db.seed.category(name = "${number}_Cat")
        val product = db.seed.product(category.id, name = "${number}_Prod", productNumber = "${number}_P")
        val vat = db.seed.defaultVatRates().first()
        val tableId = db.seed.table(tableNumber = number).id
        val session = db.seed.openSession(tableId, employee.id)
        lines.forEach { (price, status) -> db.seed.orderItem(session, product.id, price, vat, status) }
        return tableId
    }

    private suspend fun openAmountRead(
        id: Long,
        number: String,
    ): String? {
        val byId = service.getTableById(id).openAmount
        val inList =
            service
                .getAllTables(limit = null, offset = null)
                .tables
                .first { it.id == id }
                .openAmount
        val searched =
            service
                .searchTables(number, 10, false)
                .tables
                .first { it.id == id }
                .openAmount
        assertEquals(byId, inList, "list vs by id for $number")
        assertEquals(byId, searched, "search vs by id for $number")
        return byId
    }

    /** Pins the output (unchanged from H2) for sums a binary floating-point total or a lost scale would get wrong. */
    @Test
    fun `0_10 plus 0_20 reads 0_30`() {
        testDbApp(
            setupData = {
                db = it
                val tenths = tableWithLines("OA_T1", "OA_E1", "0.10" to ItemStatus.OPEN, "0.20" to ItemStatus.OPEN)
                val large = tableWithLines("OA_T2", "OA_E2", "99999999999.9999" to ItemStatus.OPEN, "0.0001" to ItemStatus.OPEN)
                val subCent = tableWithLines("OA_T3", "OA_E3", "0.0049" to ItemStatus.OPEN, "0.0001" to ItemStatus.OPEN)
                val manySmall = tableWithLines("OA_T4", "OA_E4", *Array(10) { "0.0010" to ItemStatus.OPEN })
                runBlocking {
                    assertEquals("0.30", openAmountRead(tenths, "OA_T1"))
                    assertEquals("100000000000.00", openAmountRead(large, "OA_T2"))
                    assertEquals("0.01", openAmountRead(subCent, "OA_T3"))
                    assertEquals("0.01", openAmountRead(manySmall, "OA_T4"))
                }
            },
        ) { _, _ -> }
    }

    @Test
    fun `a zero or negative open sum reads null`() {
        testDbApp(
            setupData = {
                db = it
                val zero = tableWithLines("OA_Z1", "OA_EZ1", "5.00" to ItemStatus.OPEN, "-5.00" to ItemStatus.OPEN)
                val negative = tableWithLines("OA_Z2", "OA_EZ2", "1.00" to ItemStatus.OPEN, "-3.00" to ItemStatus.OPEN)
                val belowAPrintedCent = tableWithLines("OA_Z3", "OA_EZ3", "0.0001" to ItemStatus.OPEN)
                runBlocking {
                    assertNull(openAmountRead(zero, "OA_Z1"), "an open sum of exactly zero reads null")
                    assertNull(openAmountRead(negative, "OA_Z2"), "a negative open sum reads null")
                    // Positive, so not null, even though it prints as zero.
                    assertEquals("0.00", openAmountRead(belowAPrintedCent, "OA_Z3"))
                }
            },
        ) { _, _ -> }
    }
}
