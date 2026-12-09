package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.features.customer.domain.models.NewCustomer
import org.example.project.features.customer.domain.repository.CustomerRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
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

/**
 * Round-3 BKOPF-5: when a customer is attached to the bill's table session, transactions.csv
 * must export KUNDE_NAME (full name) and KUNDE_ID (customer number). Previously KUNDE_ID was
 * always null and KUNDE_NAME carried only the first name.
 */
@Tag("testdb")
@DisplayName("DSFinV-K Bonkopf customer fields (round-3 BKOPF-5)")
class DsfinvkCustomerBonkopfTest {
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
    fun `attached customer exports name and number`() {
        var billId = 0L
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
        val customer =
            db.seed.write {
                db.seed.repository<CustomerRepository>().create(
                    NewCustomer("K-4711", "Erika", "Mustermann", null, null, null, marketingConsent = false, dataProcessingConsent = true),
                )
            }
        val tws = db.seed.tableSession("CUST1")
        val session = tws.sessionId
        db.seed.write { db.seed.repository<TableSessionRepository>().assignCustomer(session, customer.id, delivery = false, deliveryPhoneNumber = null) }
        billId =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "CUST-1",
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
        assertEquals("Erika Mustermann", row["KUNDE_NAME"])
        assertEquals("K-4711", row["KUNDE_ID"])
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
