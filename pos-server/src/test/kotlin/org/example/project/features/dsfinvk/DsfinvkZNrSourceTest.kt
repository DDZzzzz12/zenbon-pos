package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.tableSession
import org.example.project.utils.formatter.currentTimeStamp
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
 * H5 (audit 2026-07-13): Z_NR must be the gapless, printed `zbonNummer` — never the
 * database primary key, which burns values on failed attempts and diverges from the
 * printed „ZBon Nr.".
 */
@Tag("testdb")
@DisplayName("DSFinV-K Z_NR sources zbonNummer (H5)")
class DsfinvkZNrSourceTest {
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

    @Test
    fun `exported Z_NR equals zbonNummer not the primary key`() {
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 41L)
        val tws = db.seed.tableSession("ZNR1")
        val session = tws.sessionId
        val now = currentTimeStamp()
        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "ZNR-1",
                billAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("10.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )
        db.fiscal.payment(
            billId = bill,
            paymentTypeId = cash.id,
            amount = BigDecimal("10.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        val zip =
            runBlocking {
                service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
            }

        for (file in listOf(
            "cashpointclosing.csv",
            "transactions.csv",
            "transactions_tse.csv",
            "datapayment.csv",
            "allocation_groups.csv",
        )) {
            val rows = readRows(zip, file)
            assertTrue(rows.isNotEmpty(), "$file must have rows")
            assertTrue(
                rows.all { it["Z_NR"] == "41" },
                "$file must key on zbonNummer 41, got Z_NR values ${rows.map { it["Z_NR"] }.distinct()}",
            )
        }
    }

    @Test
    fun `bill BON_NR equals the printed bill number, AV rows use their reserved ranges`() {
        var orderId = 0L
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 7L)
        val tws = db.seed.tableSession("BNR1")
        val session = tws.sessionId
        val now = currentTimeStamp()
        db.fiscal.bill(
            employeeId = admin.id,
            tableSessionId = session,
            billNumber = "0123", // printed receipt number — Anhang E p. 84
            billAmount = BigDecimal("10.00"),
            paidAmount = BigDecimal("10.00"),
            tips = BigDecimal.ZERO,
            startTime = now,
            endTime = now,
            zBonId = zBon,
        )
        orderId =
            db.fiscal.order(
                orderNumber = "BNR-ORD",
                employeeId = admin.id,
                tableSessionId = session,
                orderStatus = org.example.project.core.domain.enums.order.OrderStatus.CONFIRMED,
                orderTime = now,
                orderTotal = BigDecimal("5.00"),
                tseSigningStatus = org.example.project.core.domain.enums.tse.TseSigningStatus.PENDING,
                isTraining = false,
            )

        val zip =
            runBlocking {
                service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
            }

        val rows = readRows(zip, "transactions.csv")
        val billRow = rows.single { it["BON_ID"]!!.startsWith("B-") }
        assertTrue(billRow["BON_NR"] == "123", "bill BON_NR must be the printed number, got ${billRow["BON_NR"]}")
        val orderRow = rows.single { it["BON_ID"] == "O-$orderId" }
        assertTrue(
            orderRow["BON_NR"] == (900_000_000L + orderId).toString(),
            "order BON_NR must use the 900M range, got ${orderRow["BON_NR"]}",
        )
    }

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
