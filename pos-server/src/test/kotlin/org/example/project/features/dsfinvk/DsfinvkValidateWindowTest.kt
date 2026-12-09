package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.firstShopOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertTrue

/**
 * Round-3 CONT-2: /validate uses the SAME half-open selection window as /export. A closing
 * created in the final sub-second of the end date must be counted (the old inclusive
 * atTime(23,59,59) bound silently dropped it, so validate said "no Z-reports" for an export
 * that would in fact ship one).
 */
@Tag("testdb")
@DisplayName("DSFinV-K validate window parity (round-3 CONT-2)")
class DsfinvkValidateWindowTest {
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
    fun `closing at 23-59-59-5 of the end date is counted by validate`() {
        val admin = db.seed.admin()
        val shop = db.seed.firstShopOrNull() ?: db.seed.shop()
        db.fiscal.zBon(
            shopId = shop.shopId,
            employeeId = admin.id,
            startTime = LocalDateTime(2026, 7, 13, 8, 0),
            endTime = LocalDateTime(2026, 7, 13, 23, 59, 59, 500_000_000),
            cancelledAmount = BigDecimal.ZERO,
            totalDiscounts = BigDecimal.ZERO,
            totalPosRevenue = BigDecimal.ZERO,
            adminTip = BigDecimal.ZERO,
            openingBalance = BigDecimal.ZERO,
            expenses = BigDecimal.ZERO,
            cashRevenue = BigDecimal.ZERO,
            closingBalance = BigDecimal.ZERO,
            createdAt = LocalDateTime(2026, 7, 13, 23, 59, 59, 500_000_000),
            trainingRevenue = BigDecimal.ZERO,
            trainingBillCount = 0,
            refundAmount = BigDecimal.ZERO,
            stornoBillCount = 0,
            zbonNummer = 1L,
        )

        val result = runBlocking { service.validateExportData("2026-07-13", "2026-07-13") }
        assertTrue(
            result.errors.none { it.contains("No Z-reports") },
            "the sub-second closing must be counted by validate; got errors=${result.errors}",
        )
    }
}
