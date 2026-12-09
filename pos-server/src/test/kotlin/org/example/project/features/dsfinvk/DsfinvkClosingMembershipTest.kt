package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.adminOrNew
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.firstShopOrNull
import org.example.project.testutils.seed.tableSession
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.util.zip.ZipInputStream
import kotlin.test.assertTrue

/**
 * H3/H4 (audit 2026-07-13): rows must never reference Kassenabschluss 0, and Vorgänge are
 * selected by CLOSING membership, not by the calendar range — a Vorgang covered by an
 * exported closing's window is exported even if it happened before the range start; a
 * Vorgang after the last closing is excluded (it belongs to the next, not-yet-created one).
 */
@Tag("testdb")
@DisplayName("DSFinV-K closing membership (H3/H4)")
class DsfinvkClosingMembershipTest {
    private lateinit var db: FiscalTestDb

    private val service by lazy { db.seed.dsfinvkExportService() }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    private fun admin() =
        run {
            db.seed.adminOrNew()
        }

    private fun seedZBon(
        start: LocalDateTime,
        end: LocalDateTime,
        created: LocalDateTime,
        nummer: Long,
    ): Long =
        run {
            val admin = admin()
            val shop = db.seed.firstShopOrNull() ?: db.seed.shop()
            db.fiscal.zBon(
                shopId = shop.shopId,
                employeeId = admin.id,
                startTime = start,
                endTime = end,
                cancelledAmount = BigDecimal.ZERO,
                totalDiscounts = BigDecimal.ZERO,
                totalPosRevenue = BigDecimal.ZERO,
                adminTip = BigDecimal.ZERO,
                openingBalance = BigDecimal.ZERO,
                expenses = BigDecimal.ZERO,
                cashRevenue = BigDecimal.ZERO,
                closingBalance = BigDecimal.ZERO,
                createdAt = created,
                trainingRevenue = BigDecimal.ZERO,
                trainingBillCount = 0,
                refundAmount = BigDecimal.ZERO,
                stornoBillCount = 0,
                zbonNummer = nummer,
            )
        }

    private fun seedBillIn(
        zBon: Long,
        at: LocalDateTime,
    ): Long =
        run {
            val admin = admin()
            val tws = db.seed.tableSession("CM-${at.hour}${at.minute}")
            val session = tws.sessionId
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "CM-${at.hour}${at.minute}",
                billAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("10.00"),
                tips = BigDecimal.ZERO,
                startTime = at,
                endTime = at,
                zBonId = zBon,
            )
        }

    private fun seedOrderAt(
        at: LocalDateTime,
        number: String,
    ): Long =
        run {
            val admin = admin()
            val tws = db.seed.tableSession("CMO-$number")
            val session = tws.sessionId
            db.fiscal.order(
                orderNumber = number,
                employeeId = admin.id,
                tableSessionId = session,
                orderStatus = OrderStatus.CONFIRMED,
                orderTime = at,
                orderTotal = BigDecimal("5.00"),
                tseSigningStatus = TseSigningStatus.PENDING,
                isTraining = false,
            )
        }

    private fun export(
        startDate: String,
        endDate: String,
    ): ByteArray =
        runBlocking {
            service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = startDate, endDate = endDate))
        }

    /** Quote-aware single-line CSV split (';' separator, '"' encapsulator). */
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

    @Test
    fun `order after the last closing is excluded and no row carries Z_NR 0`() {
        val zBon =
            seedZBon(
                start = LocalDateTime(2026, 7, 13, 8, 0),
                end = LocalDateTime(2026, 7, 13, 18, 0),
                created = LocalDateTime(2026, 7, 13, 18, 0),
                nummer = 1L,
            )
        seedBillIn(zBon, LocalDateTime(2026, 7, 13, 12, 0))
        val late = seedOrderAt(LocalDateTime(2026, 7, 13, 20, 0), "LATE-1") // after the closing window

        val zip = export("2026-07-13", "2026-07-13")

        for (file in listOf("transactions.csv", "transactions_tse.csv", "lines.csv", "datapayment.csv")) {
            val rows = readRows(zip, file)
            assertTrue(rows.none { it["Z_NR"] == "0" }, "$file must not reference Kassenabschluss 0")
            assertTrue(
                rows.none { it["BON_ID"] == "O-$late" },
                "$file must not contain the uncovered order O-$late",
            )
        }
    }

    @Test
    fun `closing spanning midnight exports its pre-range orders`() {
        val zBon =
            seedZBon(
                start = LocalDateTime(2026, 7, 13, 17, 0),
                end = LocalDateTime(2026, 7, 14, 0, 30),
                created = LocalDateTime(2026, 7, 14, 0, 30), // created Tuesday → belongs to Tuesday's export
                nummer = 1L,
            )
        seedBillIn(zBon, LocalDateTime(2026, 7, 13, 23, 0))
        val mondayOrder = seedOrderAt(LocalDateTime(2026, 7, 13, 23, 50), "MID-1")

        val zip = export("2026-07-14", "2026-07-14")

        val transactions = readRows(zip, "transactions.csv")
        assertTrue(
            transactions.any { it["BON_ID"] == "O-$mondayOrder" },
            "order inside the exported closing's window must be exported even though it predates the range start",
        )
        assertTrue(transactions.none { it["Z_NR"] == "0" })
    }
}
