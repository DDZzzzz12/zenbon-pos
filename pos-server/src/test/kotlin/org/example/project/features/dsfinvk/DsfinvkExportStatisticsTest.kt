package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.features.dsfinvk.domain.service.DsfinvkExportService
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.fiscalTestApp
import org.example.project.testutils.seed.tableSession
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * admin17 NOTE-12: the DSFinV-K "Vorschau" showed Gesamtumsatz 287,90 beside a Z-Bon whose Umsatz was
 * 258,52 — it re-summed Σ billAmount + owner tips over every bill of the closing, so the 29,38 € of
 * Rabatte were still in it. It now reads the closings' own stored figures.
 */
@Tag("testdb")
@DisplayName("DSFinV-K preview totals = the closings' stored figures")
class DsfinvkExportStatisticsTest {
    private fun FiscalTestDb.seedClosing() {
        val shop = seed.shop()
        val admin = seed.admin()
        val vat = seed.defaultVatRates().first()
        val tws = seed.tableSession("DSF-STAT")
        val zBon = fiscal.zBonFullDay(shop.shopId, admin.id)
        val now = currentTimeStamp()
        fiscal.updateZBon(zBon, "total_pos_revenue" to BigDecimal("258.5200"), "admin_tip_revenue" to BigDecimal("4.0000"))
        fiscal.vatGroup(zBon, vat, netAmount = BigDecimal("217.2400"), vatAmount = BigDecimal("41.2800"), grossAmount = BigDecimal("258.5200"))
        // The bill behind it: 283,90 billed, 29,38 promotions, 4,00 owner tip. Σ billAmount +
        // owner tip (the old figure) would be 287,90.
        fiscal.bill(
            employeeId = tws.employeeId,
            tableSessionId = tws.sessionId,
            billNumber = "DSF-1",
            billAmount = BigDecimal("283.9000"),
            promotionAmount = BigDecimal("29.3800"),
            tips = BigDecimal("4.0000"),
            tipRecipient = TipRecipient.OWNER,
            paidAmount = BigDecimal("258.5200"),
            startTime = now,
            endTime = now,
            isTraining = false,
            zBonId = zBon,
        )
    }

    @Test
    fun `the preview's Gesamtumsatz and MwSt are the closings' Umsatz and VAT groups`() =
        fiscalTestApp(setupData = { seedClosing() }) { _, _ ->
            val today = currentTimeStamp().date.toString()
            val stats = runBlocking { GlobalContext.get().get<DsfinvkExportService>().getExportStatistics(today, today) }

            assertEquals(1, stats.totalZBons)
            assertEquals(0, BigDecimal("258.52").compareTo(BigDecimal(stats.totalRevenue)), "Z-Bon Umsatz, got ${stats.totalRevenue}")
            assertEquals(0, BigDecimal("41.28").compareTo(BigDecimal(stats.totalVatAmount)), "Z-Bon VAT groups, got ${stats.totalVatAmount}")
        }
}
