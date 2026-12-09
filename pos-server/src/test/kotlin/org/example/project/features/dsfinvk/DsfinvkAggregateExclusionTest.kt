package org.example.project.features.dsfinvk

import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.dsfinvkEntries
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.dsfinvkPeriodOf
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.tableSession
import org.example.project.testutils.seed.zBonRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("testdb")
class DsfinvkAggregateExclusionTest {
    private lateinit var db: FiscalTestDb

    @org.junit.jupiter.api.Test
    fun `training bill revenue never reaches businesscases`() {
        val trainZBon = db.fiscal.zBonFullDay(shop.shopId, employee.id, nummer = 5L)
        val tws = db.seed.tableSession("TRAIN1")
        val session =
            tws.sessionId
        val now =
            org.example.project.utils.formatter
                .currentTimeStamp()
        val trainingBill =
            db.fiscal.bill(
                employeeId = employee.id,
                tableSessionId = session,
                billNumber = "5001",
                billAmount = java.math.BigDecimal("50.00"),
                paidAmount = java.math.BigDecimal("50.00"),
                tips = java.math.BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = trainZBon,
                isTraining = true,
            )
        db.fiscal.orderItem(
            sessionId = session,
            productId = db.seed.createProduct(db.seed.category("Train Cat").id, "Coffee", "COF").id,
            unitPrice = java.math.BigDecimal("50.00"),
            finalPrice = java.math.BigDecimal("50.00"),
            vatId = db.seed.defaultVatRates()[0],
            itemStatus = org.example.project.core.domain.enums.order.ItemStatus.PAID,
            takeAway = false,
            billId = trainingBill,
        )
        // AVTraining Vorgänge „haben keine Auswirkungen auf den Kassenabschluss" (Anhang B, H6).
        val rows =
            listOf(db.seed.zBonRecord(trainZBon)).let { zBons ->
                service.generateBusinessCases(db.seed.dsfinvkPeriodOf(zBons.map { it.id }), zBons, "K1")
            }
        org.junit.jupiter.api.Assertions.assertTrue(
            rows.isEmpty(),
            "training bill must not aggregate into Z_GV_Typ, got $rows",
        )
    }

    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord
    private var zBon = 0L
    private val service by lazy { db.seed.dsfinvkExportService(json = Json { ignoreUnknownKeys = true }) }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
        shop = db.seed.shop()
        employee = db.seed.admin()
        zBon = db.fiscal.zBonFullDay(shop.shopId, employee.id)
    }

    @AfterEach
    fun teardown() = db.close()

    private fun entry(
        beleg: String,
        aggregate: Boolean,
    ): Long =
        db.seed.kassenbuchEntry(
            shopId = shop.shopId,
            employeeId = employee.id,
            headerData =
                KassenbuchDto.KassenbuchData(
                    entryType = KassenbuchEntryType.CASH_SALE,
                    belegNr = beleg,
                    vorzBetrag = "100.0",
                    belegDatum = "09.07.2026",
                    belegtext = "x",
                    isZbonAggregate = aggregate,
                ),
            lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = "100.0", ustSatz = "19")),
        )

    @Test
    fun `the exportable filter drops the aggregate KB- row while keeping the manual entry`() {
        val aggregate = entry("2026-07-0600", aggregate = true)
        val manual = entry("2026-07-0601", aggregate = false)
        val all = db.seed.dsfinvkEntries(listOf(aggregate, manual))
        // exactly the filter generateExport applies to all five consumers (§3):
        val exportable = all.filter { !it.header.isZbonAggregate }

        val aggBonId = "KB-$aggregate"
        val manBonId = "KB-$manual"

        val lineRows = service.generateKassenbuchLineItems(exportable, listOf(db.seed.zBonRecord(zBon)), "K1")
        assertFalse(lineRows.any { it.bonId == aggBonId }, "aggregate excluded from lines.csv")
        assertTrue(lineRows.any { it.bonId == manBonId }, "manual entry retained")

        // sanity: without the filter the aggregate WOULD appear (proves the filter matters)
        val unfiltered = service.generateKassenbuchLineItems(all, listOf(db.seed.zBonRecord(zBon)), "K1")
        assertTrue(unfiltered.any { it.bonId == aggBonId })
    }
}
