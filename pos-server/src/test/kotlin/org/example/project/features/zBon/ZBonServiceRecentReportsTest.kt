package org.example.project.features.zBon

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.features.zBon.data.service.ZBonServiceImpl
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.testutils.atStoredPrecision
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.zbon.ZBonServicePorts
import org.example.project.testutils.seed.zbon.notUsed
import org.example.project.testutils.seed.zbon.zBon
import org.example.project.testutils.seed.zbon.zBonService
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

@DisplayName("ZBonServiceImpl getRecentReports")
@Tag("testdb")
class ZBonServiceRecentReportsTest {
    private lateinit var db: TestDbScope
    private lateinit var service: ZBonServiceImpl
    private lateinit var employee: UUID
    private var shop = 0L

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        employee = db.seed.admin().id
        shop = db.seed.shop().shopId

        service =
            db.seed.zBonService(
                ZBonServicePorts(
                    configManager = simpleConfigManager(),
                    terminalRepository = notUsed(),
                ),
            )
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    @Test
    fun `returns reports ordered by descending id`() =
        runBlocking {
            val older = createZBon(zbonNummer = 1L, totalPosRevenue = BigDecimal("100.00"))
            val newer = createZBon(zbonNummer = 2L, totalPosRevenue = BigDecimal("200.00"))
            val newest = createZBon(zbonNummer = 3L, totalPosRevenue = BigDecimal("300.00"))

            val reports = service.getRecentReports(limit = 2)

            assertEquals(2, reports.size)
            assertEquals(newest.id, reports[0].id)
            assertEquals(newer.id, reports[1].id)
        }

    @Test
    fun `returns all reports when count is below limit`() =
        runBlocking {
            createZBon(zbonNummer = 1L, totalPosRevenue = BigDecimal("50.00"))

            val reports = service.getRecentReports(limit = 5)

            assertEquals(1, reports.size)
            assertEquals(1L, reports[0].zbonNummer)
            assertEquals("50.00", reports[0].totalRevenue)
        }

    @Test
    fun `returns empty list when no reports exist`() =
        runBlocking {
            val reports = service.getRecentReports(limit = 5)

            assertEquals(0, reports.size)
        }

    @Test
    fun `maps summary fields correctly`() =
        runBlocking {
            // atStoredPrecision: the column holds microseconds, the Linux clock offers nanoseconds.
            val now = currentTimeStamp().atStoredPrecision()
            val report =
                createZBon(
                    zbonNummer = 42L,
                    totalPosRevenue = BigDecimal("123.45"),
                    startTime = now,
                    endTime = now,
                )

            val reports = service.getRecentReports(limit = 1)

            assertEquals(1, reports.size)
            val summary = reports[0]
            assertEquals(report.id, summary.id)
            assertEquals(42L, summary.zbonNummer)
            assertEquals("123.45", summary.totalRevenue)
            assertEquals(report.startTime.toString(), summary.startTime)
            assertEquals(report.endTime.toString(), summary.endTime)
            // Resolved server-side from ConfigKey.DEFAULT_CURRENCY (IShopConfigurationManager),
            // not a client-side constant — see ZBonServiceImpl.getRecentReports.
            assertEquals("EUR", summary.currency)
        }

    private fun createZBon(
        zbonNummer: Long,
        totalPosRevenue: BigDecimal,
        startTime: LocalDateTime = currentTimeStamp(),
        endTime: LocalDateTime = currentTimeStamp(),
    ): ZBonRecord {
        val id = db.fiscalRows.zBonOver(shop, employee, startTime, endTime, zbonNummer)
        db.fiscalRows.updateZBon(id, "total_pos_revenue" to totalPosRevenue)
        return db.seed.zBon(id)
    }

    private fun simpleConfigManager(): IShopConfigurationManager {
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(
            IShopConfigurationManager::class.java.classLoader,
            arrayOf(IShopConfigurationManager::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getDefaultCurrency" -> "EUR"
                else -> throw NotImplementedError(
                    "Stub: IShopConfigurationManager.${method.name} should not be called in this test",
                )
            }
        } as IShopConfigurationManager
    }
}
