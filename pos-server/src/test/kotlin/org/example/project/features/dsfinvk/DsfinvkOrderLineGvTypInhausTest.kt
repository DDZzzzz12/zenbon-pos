package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.createProduct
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
import kotlin.test.assertEquals

/**
 * Round-3 BPOS-2/3/4:
 *  - an ordered line mirrors the goods classification (a Pfand-return line is a
 *    PfandRueckzahlung, not a hardcoded "Umsatz"), and the reversal sign lives in MENGE
 *    (STK_BR keeps the positive Grundpreis) — Tz. 4.2.5.
 *  - tender/promo/tip/kassenbuch lines carry an EMPTY INHAUS (Anhang G allows '').
 */
@Tag("testdb")
@DisplayName("DSFinV-K order-line GV_TYP + INHAUS (round-3 BPOS-2/3/4)")
class DsfinvkOrderLineGvTypInhausTest {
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

    private fun export(): ByteArray =
        runBlocking {
            service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
        }

    @Test
    fun `Pfand-return order line exports PfandRueckzahlung with sign in MENGE`() {
        var orderBonId = ""
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 1L)
        val tws = db.seed.tableSession("OLP1")
        val session = tws.sessionId
        val now = currentTimeStamp()
        val product = db.seed.createProduct(db.seed.category("Pfand Cat").id, "Leergut", "LEER")
        db.seed.rows.update("product", mapOf("is_deposit_return" to true), mapOf("id" to product.id))
        val order =
            db.fiscal.order(
                orderNumber = "ORD-PFAND",
                employeeId = admin.id,
                tableSessionId = session,
                orderStatus = OrderStatus.CONFIRMED,
                orderTime = now,
                orderTotal = BigDecimal("-0.25"),
                tseSigningStatus = TseSigningStatus.PENDING,
                isTraining = false,
            )
        db.fiscal.orderItem(
            sessionId = session,
            orderId = order,
            productId = product.id,
            unitPrice = BigDecimal("-0.25"),
            finalPrice = BigDecimal("-0.25"),
            vatId = db.seed.defaultVatRates()[0],
            itemStatus = ItemStatus.OPEN,
            takeAway = false,
        )
        orderBonId = "O-$order"

        val line = readRows(export(), "lines.csv").single { it["BON_ID"] == orderBonId }
        assertEquals(DsfinvkExportDto.BusinessCaseTypes.PFAND_RUECKZAHLUNG, line["GV_TYP"])
        assertEquals("-1,000", line["MENGE"], "reversal sign lives in MENGE")
        assertEquals("0,25", line["STK_BR"], "STK_BR keeps the positive Grundpreis")
    }

    @Test
    fun `tip line carries empty INHAUS`() {
        var billBonId = ""
        val admin = db.seed.admin()
        val shop = db.seed.shop()
        val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 1L)
        val tws = db.seed.tableSession("OLT1")
        val session = tws.sessionId
        val now = currentTimeStamp()
        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "TIP-1",
                billAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("11.00"),
                tips = BigDecimal("1.00"),
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )
        db.fiscal.orderItem(
            sessionId = session,
            productId = db.seed.createProduct(db.seed.category("Tip Cat").id, "Kaffee", "KAF").id,
            unitPrice = BigDecimal("10.00"),
            finalPrice = BigDecimal("10.00"),
            vatId = db.seed.defaultVatRates()[0],
            itemStatus = ItemStatus.PAID,
            takeAway = false,
            billId = bill,
        )
        billBonId = "B-$bill"

        val tipRow =
            readRows(export(), "lines.csv")
                .single { it["BON_ID"] == billBonId && it["GV_TYP"].orEmpty().startsWith("Trinkgeld") }
        assertEquals("", tipRow["INHAUS"], "a tip is not an Inhaus/Außerhaus goods sale")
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
