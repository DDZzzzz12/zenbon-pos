package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.tableSession
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the DSFinV-K export makes of rows whose Postgres scan order is not their id order. On H2 (formerly the test engine) a read without
 * `ORDER BY` returned primary-key order; on Postgres a sequential scan returns heap order, an index scan returns
 * index-entry order (the export's reads here are index scans), and an `UPDATE` writes a new tuple version at the end of
 * the heap. Bills (signing status, `zbon_id` stamp) and order lines are updated after insert in production, so their
 * scan order need not be their id order.
 *
 * One closing, two bills, each with three lines at 19 %:
 * - bill 1 (`HEAP-1`): `HP-PF` (a Pfand article, 1.00, inserted first), `HP-A` (1.10), `HP-B` (1.50).
 *   Netted one by one the three lines give 0.84 + 0.92 + 1.26 = 3.02, the bill's single netting is
 *   round(3.60 / 1.19, 2) = 3.03: `lines_vat.csv` puts that residual cent on the LAST line of the VAT
 *   group in emission order (`applyLineVatGroupResidual`). In `businesscases.csv` the bill has two
 *   revenue groups on key 1, Pfand (1.00 → 0.84) and Umsatz (2.60 → 2.18), against the stored net 3.03:
 *   `BillVatNetting.revenueNets` puts that cent on the LAST revenue group in first-seen order.
 * - bill 2 (`HEAP-2`): `HP-C`, `HP-D`, `HP-E` at 2.00 each (no residual: 3 × 1.68 = 5.04 = round(6.00 / 1.19, 2)).
 *
 * Moves: after every line is inserted, `HP-PF`'s row is updated ([LineMove]); the bills are stamped with the closing's
 * `zbon_id` bill 2 first, then bill 1, so bill 1's tuple and its `idx_bill_zbon_id` entry move behind bill 2's. Each
 * case first asserts the heap order (`ORDER BY ctid`) and the index-scan plans, then that the export follows id order
 * anyway (R6-Q2 (b)). On the start code, the export followed the index-entry order: bill 2 first, and under
 * [LineMove.BILL_REASSIGNED] HP-PF numbered POS_ZEILE 3 with the residual cent on it (slice-6 Task 2 report).
 */
@Tag("postgres")
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@DisplayName("DSFinV-K line order and residual cents against the Postgres index-entry order")
class DsfinvkHeapOrderPostgresTest {
    private lateinit var db: FiscalTestDb
    private val service by lazy { db.seed.dsfinvkExportService() }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun teardown() = db.close()

    /**
     * R6-Q2 (b): every read is ordered by id, so neither move changes a byte. Bill 1 comes first, its lines are
     * numbered HP-PF, HP-A, HP-B, and the residual cent (R6-Q9) lands on the last line of the VAT group in id order,
     * HP-B (1,27 / 0,23), and in `businesscases.csv` on bill 1's last revenue group in id order, Umsatz (HP-PF, a Pfand
     * line, is seen first): Pfand 0,84 / 0,16 listed first, Umsatz 7,23 / 1,37.
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(LineMove::class)
    fun `lines follow id order whatever the index-entry order`(move: LineMove) {
        val seeded = seed(move)
        val out = observe(seeded)
        val b1 = "B-${seeded.bill1}"
        val b2 = "B-${seeded.bill2}"
        assertAll(
            {
                assertEquals(
                    listOf(
                        Triple(b1, "1", "HP-PF"),
                        Triple(b1, "2", "HP-A"),
                        Triple(b1, "3", "HP-B"),
                        Triple(b2, "1", "HP-C"),
                        Triple(b2, "2", "HP-D"),
                        Triple(b2, "3", "HP-E"),
                    ),
                    out.lines,
                    "lines.csv lists the bills and each bill's lines in id order, whatever the scan order (plans: ${out.plans})",
                )
            },
            {
                assertEquals(
                    listOf(
                        listOf(b1, "1", "1,00", "0,84", "0,16"),
                        listOf(b1, "2", "1,10", "0,92", "0,18"),
                        listOf(b1, "3", "1,50", "1,27", "0,23"),
                        listOf(b2, "1", "2,00", "1,68", "0,32"),
                        listOf(b2, "2", "2,00", "1,68", "0,32"),
                        listOf(b2, "3", "2,00", "1,68", "0,32"),
                    ),
                    out.lineVats,
                    "lines_vat.csv puts bill 1's residual cent on its last line in id order, HP-B (POS_ZEILE 3: 1,27 / 0,23)",
                )
            },
            {
                assertEquals(
                    listOf(
                        listOf("Pfand", "1", "1,00", "0,84", "0,16"),
                        listOf("Umsatz", "1", "8,60", "7,23", "1,37"),
                    ),
                    out.cases,
                    "businesscases.csv lists Pfand first (bill 1 is read first, HP-PF its first line) and puts bill 1's " +
                        "residual cent on its last revenue group seen, Umsatz: Pfand 0,84 / 0,16, Umsatz 7,23 / 1,37",
                )
            },
        )
    }

    /** How HP-PF's row is moved behind HP-A's and HP-B's in the heap. */
    enum class LineMove {
        /** An update of a non-indexed column (`take_away`): the tuple moves, the index entries do not. */
        HOT_UPDATE,

        /** `bill_id` cleared and set again: the tuple and its `idx_order_item_bill_id` entry both move. */
        BILL_REASSIGNED,
    }

    private class Observed(
        val lines: List<Triple<String?, String?, String?>>,
        val lineVats: List<List<String?>>,
        val cases: List<List<String?>>,
        val plans: String,
    )

    /** Asserts the heap order the seed set up, then exports and reads back the three files. */
    private fun observe(seeded: Seeded): Observed {
        assertEquals(
            listOf("HP-A", "HP-B", "HP-PF"),
            heapOrderOfLines(seeded.bill1),
            "precondition: HP-PF's updated tuple sits behind HP-A's and HP-B's in the heap",
        )
        assertEquals(
            listOf(seeded.bill2, seeded.bill1),
            heapOrderOfBills(),
            "precondition: bill 1's tuple, stamped last, sits behind bill 2's in the heap",
        )
        val plans =
            "t_order_item: " + plan("SELECT * FROM t_order_item WHERE bill_id = ${seeded.bill1}") +
                "; bill: " + plan("SELECT * FROM bill WHERE zbon_id = ${seeded.zBonId}")
        assertTrue(
            "Index Scan using idx_order_item_bill_id" in plans && "Index Scan using idx_bill_zbon_id" in plans,
            "plan changed — precondition, not an export regression: expected index scans on idx_order_item_bill_id and " +
                "idx_bill_zbon_id, got $plans",
        )
        val zip = runBlocking { service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01")) }
        return Observed(
            lines = readRows(zip, "lines.csv").map { Triple(it["BON_ID"], it["POS_ZEILE"], seeded.productNumbers[it["ART_NR"]]) },
            lineVats = readRows(zip, "lines_vat.csv").map { listOf(it["BON_ID"], it["POS_ZEILE"], it["POS_BRUTTO"], it["POS_NETTO"], it["POS_UST"]) },
            cases =
                readRows(zip, "businesscases.csv").map {
                    listOf(it["GV_TYP"], it["UST_SCHLUESSEL"], it["Z_UMS_BRUTTO"], it["Z_UMS_NETTO"], it["Z_UST"])
                },
            plans = plans,
        )
    }

    /** The top node of Postgres' plan for [sql], for the assertion messages. */
    private fun plan(sql: String): String =
        db.sql
            .strings("EXPLAIN $sql")
            .firstOrNull()
            .orEmpty()

    private class Seeded(
        val bill1: Long,
        val bill2: Long,
        val zBonId: Long,
        /** Product number by product id (`ART_NR` is the product id). */
        val productNumbers: Map<String, String>,
    )

    private fun seed(move: LineMove): Seeded {
        val productNumbers = mutableMapOf<String, String>()
        val ids =
            run {
                val admin = db.seed.admin()
                val shop = db.seed.shop()
                val cash = db.seed.paymentType("Cash", isCash = true)
                val session = db.seed.tableSession("HEAP").sessionId
                val category = db.seed.category("Heap Cat").id
                val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id)
                val vat19 =
                    db.seed.vat("A", "Normal", "0.1900")
                val now = currentTimeStamp()

                fun bill(
                    number: String,
                    gross: String,
                    net: String,
                ): Long {
                    val bill =
                        db.fiscal.bill(
                            employeeId = admin.id,
                            tableSessionId = session,
                            billNumber = number,
                            billAmount = BigDecimal(gross),
                            paidAmount = BigDecimal(gross),
                            tips = BigDecimal.ZERO,
                            startTime = now,
                            endTime = now,
                        )
                    db.fiscal.billVatDetail(
                        billId = bill,
                        vatId = vat19,
                        netAmount = BigDecimal(net),
                        vatAmount = BigDecimal(gross) - BigDecimal(net),
                        totalAmount = BigDecimal(gross),
                    )
                    db.fiscal.payment(
                        billId = bill,
                        paymentTypeId = cash.id,
                        amount = BigDecimal(gross),
                        currency = "EUR",
                        paymentStatus = PaymentStatus.COMPLETED,
                        paymentTime = now,
                    )
                    return bill
                }

                fun line(
                    bill: Long,
                    number: String,
                    price: String,
                    deposit: Boolean = false,
                ): Long {
                    val product = db.seed.createProduct(category, "Heap $number", number)
                    if (deposit) db.seed.rows.update("product", mapOf("is_deposit" to true), mapOf("id" to product.id))
                    productNumbers[product.id.toString()] = number
                    return db.fiscal.orderItem(
                        sessionId = session,
                        billId = bill,
                        productId = product.id,
                        unitPrice = BigDecimal(price),
                        finalPrice = BigDecimal(price),
                        vatId = vat19,
                        itemStatus = ItemStatus.PAID,
                        takeAway = false,
                    )
                }

                val bill1 = bill("HEAP-1", "3.60", "3.03")
                val bill2 = bill("HEAP-2", "6.00", "5.04")
                val pfandLine = line(bill1, "HP-PF", "1.00", deposit = true)
                line(bill1, "HP-A", "1.10")
                line(bill1, "HP-B", "1.50")
                line(bill2, "HP-C", "2.00")
                line(bill2, "HP-D", "2.00")
                line(bill2, "HP-E", "2.00")
                listOf(bill1, bill2, pfandLine, zBon)
            }
        val (bill1, bill2, pfandLine, zBonId) = ids
        when (move) {
            LineMove.HOT_UPDATE -> db.fiscal.updateOrderItem(pfandLine, "take_away" to false)
            LineMove.BILL_REASSIGNED -> {
                db.fiscal.updateOrderItem(pfandLine, "bill_id" to null)
                db.fiscal.updateOrderItem(pfandLine, "bill_id" to bill1)
            }
        }
        db.fiscal.updateBill(bill2, "zbon_id" to zBonId)
        db.fiscal.updateBill(bill1, "zbon_id" to zBonId)
        return Seeded(bill1 = bill1, bill2 = bill2, zBonId = zBonId, productNumbers = productNumbers)
    }

    private fun heapOrderOfLines(billId: Long): List<String> =
        db.sql
            .strings(
                "SELECT p.product_number FROM t_order_item i JOIN product p ON p.id = i.product_id " +
                    "WHERE i.bill_id = ? ORDER BY i.ctid",
                billId,
            ).map { checkNotNull(it) }

    private fun heapOrderOfBills(): List<Long> = db.sql.longs("SELECT id FROM bill ORDER BY ctid")

    private fun splitCsvLine(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && inQuotes && i + 1 < line.length && line[i + 1] == '"' -> {
                    cur.append('"')
                    i++
                }
                c == '"' -> inQuotes = !inQuotes
                c == ';' && !inQuotes -> {
                    out.add(cur.toString())
                    cur.clear()
                }
                else -> cur.append(c)
            }
            i++
        }
        out.add(cur.toString())
        return out
    }

    private fun readRows(
        zip: ByteArray,
        name: String,
    ): List<Map<String, String>> {
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name.substringAfterLast('/') == name) {
                    val lines =
                        zis
                            .readBytes()
                            .decodeToString()
                            .split("\r\n")
                            .filter { it.isNotBlank() }
                    if (lines.size < 2) return emptyList()
                    val header = splitCsvLine(lines.first())
                    return lines.drop(1).map { header.zip(splitCsvLine(it)).toMap() }
                }
                entry = zis.nextEntry
            }
        }
        error("$name not found in export zip")
    }
}
