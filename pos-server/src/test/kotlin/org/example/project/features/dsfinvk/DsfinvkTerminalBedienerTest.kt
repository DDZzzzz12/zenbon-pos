package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.firstShopOrNull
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
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * A login-less order station books every order against ONE shared employee row, which has no
 * `employee_info` by design — a personnel record belongs to a person, and a device is not one.
 * BEDIENER_NAME therefore fell through to that row's raw username and a station's orders exported
 * `terminal-device`: lowercase developer text in the operator column of a German fiscal document.
 *
 * BEDIENER_ID is unaffected and must stay `TERMINAL-DEVICE` — it is already in shipped exports, and
 * audit BKOPF-9 exists precisely because the employee number was once written into both fields. So
 * this pins both halves: the name is the account's own internal label, and the two stay distinct.
 */
@Tag("testdb")
@DisplayName("DSFinV-K Bonkopf operator fields for the shared device account")
class DsfinvkTerminalBedienerTest {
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
    fun `a bill booked by the device account exports its display name, not its username`() {
        var billId = 0L
        val admin = db.seed.admin()
        val device = db.seed.employeeByUsername(TerminalEmployee.USERNAME)
        val shop = db.seed.firstShopOrNull() ?: db.seed.shop()
        val now = currentTimeStamp()
        val zBon =
            db.fiscal.zBon(
                shopId = shop.shopId,
                employeeId = admin.id,
                startTime = now,
                endTime = now,
                cancelledAmount = BigDecimal.ZERO,
                totalDiscounts = BigDecimal.ZERO,
                totalPosRevenue = BigDecimal.ZERO,
                adminTip = BigDecimal.ZERO,
                openingBalance = BigDecimal.ZERO,
                expenses = BigDecimal.ZERO,
                cashRevenue = BigDecimal.ZERO,
                closingBalance = BigDecimal.ZERO,
                createdAt = now,
                trainingRevenue = BigDecimal.ZERO,
                trainingBillCount = 0,
                refundAmount = BigDecimal.ZERO,
                stornoBillCount = 0,
                zbonNummer = 1L,
            )
        val tws = db.seed.tableSession("STATION1")
        billId =
            db.fiscal.bill(
                employeeId = device.id,
                tableSessionId = tws.sessionId,
                billNumber = "STATION-1",
                billAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("10.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )

        val zip =
            runBlocking {
                service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
            }
        val row = readRows(zip, "transactions.csv").single { it["BON_ID"] == "B-$billId" }

        assertEquals(TerminalEmployee.DISPLAY_NAME, row["BEDIENER_NAME"])
        assertEquals(TerminalEmployee.EMPLOYEE_NUMBER, row["BEDIENER_ID"])
        // BKOPF-9: the operator's name and id are different kinds of value and must not coincide.
        assertNotEquals(row["BEDIENER_ID"], row["BEDIENER_NAME"])
        // The technical username must not reach a fiscal export at all.
        assertNotEquals(TerminalEmployee.USERNAME, row["BEDIENER_NAME"])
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
                    val header = lines.first().split(";").map { it.trim('"') }
                    return lines.drop(1).map { line ->
                        header.zip(line.split(";").map { it.trim('"') }).toMap()
                    }
                }
                entry = zis.nextEntry
            }
        }
        error("$name not found")
    }
}
