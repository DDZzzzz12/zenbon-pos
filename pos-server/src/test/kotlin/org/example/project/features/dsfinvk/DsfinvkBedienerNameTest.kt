package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.dto.employee.EmployeeInfoDto
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.employeeInfoService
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
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals

/**
 * BEDIENER_NAME is the person's HR name, which the export reads through `employees.info_id`
 * (`Employee.employeeInfo`). The personnel record is created through the service, so this pins that the
 * repository writes that back-reference itself: a record without it would export the username (R4-0).
 */
@Tag("testdb")
@DisplayName("DSFinV-K BEDIENER_NAME from a personnel record created through the service")
class DsfinvkBedienerNameTest {
    private lateinit var db: FiscalTestDb

    private val service by lazy { db.seed.dsfinvkExportService() }
    private val employeeInfo by lazy { db.seed.employeeInfoService() }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    @Test
    fun `a bill booked by an employee with a personnel record exports the HR name`() {
        val cashierId: UUID = db.seed.cashier().id
        runBlocking {
            employeeInfo.createEmployeeInfo(
                EmployeeInfoDto.CreateEmployeeInfoRequestDto(
                    employeeId = cashierId.toString(),
                    firstName = "Ada",
                    lastName = "Lovelace",
                ),
            )
        }
        val billId = createBill(cashierId)

        val zip =
            runBlocking {
                service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
            }
        val row = readRows(zip, "transactions.csv").single { it["BON_ID"] == "B-$billId" }

        assertEquals("Ada Lovelace", row["BEDIENER_NAME"])
        assertEquals("CSH001", row["BEDIENER_ID"])
    }

    /** One closed bill by [employee] under a Z-Bon. Requires a transaction. */
    private fun createBill(employeeId: UUID): Long {
        val admin = db.seed.admin()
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
        val tws = db.seed.tableSession("T1")
        return db.fiscal.bill(
            employeeId = employeeId,
            tableSessionId = tws.sessionId,
            billNumber = "HR-1",
            billAmount = BigDecimal("10.00"),
            paidAmount = BigDecimal("10.00"),
            tips = BigDecimal.ZERO,
            startTime = now,
            endTime = now,
            zBonId = zBon,
        )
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
