package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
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
import kotlin.test.assertEquals

/**
 * Round-3 CONT-3/KABS-7: Z_BUCHUNGSTAG in cashpointclosing.csv is the trading-day deviation
 * marker — filled only when the closing's window START day differs from its creation day (an
 * after-midnight closing books to the previous trading day); empty for a same-day closing.
 */
@Tag("testdb")
@DisplayName("DSFinV-K Z_BUCHUNGSTAG trading-day deviation (round-3 CONT-3/KABS-7)")
class DsfinvkBuchungstagTest {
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

    private fun seedZBon(
        start: LocalDateTime,
        created: LocalDateTime,
        nummer: Long,
        billStart: LocalDateTime = start,
    ): Unit =
        run {
            val admin =
                db.seed.adminOrNew()
            val shop = db.seed.firstShopOrNull() ?: db.seed.shop()
            val zBon =
                db.fiscal.zBon(
                    shopId = shop.shopId,
                    employeeId = admin.id,
                    startTime = start,
                    endTime = created,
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
            val tws = db.seed.tableSession("BT-$nummer")
            val session = tws.sessionId
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "BT-$nummer",
                billAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("10.00"),
                tips = BigDecimal.ZERO,
                startTime = billStart,
                endTime = created,
                zBonId = zBon,
            )
        }

    @Test
    fun `same-day closing empty, cross-midnight closing carries the previous trading date`() {
        // nummer 1: opens and closes the same calendar day -> no deviation
        seedZBon(
            start = LocalDateTime(2026, 7, 13, 8, 0),
            created = LocalDateTime(2026, 7, 13, 18, 0),
            nummer = 1L,
        )
        // nummer 2: opened the previous day, closed after midnight -> books to 2026-07-14
        seedZBon(
            start = LocalDateTime(2026, 7, 14, 17, 0),
            created = LocalDateTime(2026, 7, 15, 0, 30),
            nummer = 2L,
        )

        val zip =
            runBlocking {
                service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
            }
        val rows = readRows(zip, "cashpointclosing.csv").associateBy { it["Z_NR"] }
        assertEquals("", rows["1"]!!["Z_BUCHUNGSTAG"], "same-day closing must leave Z_BUCHUNGSTAG empty")
        assertEquals("2026-07-14", rows["2"]!!["Z_BUCHUNGSTAG"], "after-midnight closing books to its window-start day")
    }

    /**
     * E2E-2026-09-22 R3-2. A closing's window opens at the PREVIOUS closing's timestamp, which for a
     * shop that closes every evening is the evening before — so `startTime`'s day is yesterday on
     * every ordinary closing, and the day before a Ruhetag after one. In the production archive 136
     * of 140 closings had `start_time::date <> created_at::date`, and Z 137, created on 09.09., was
     * exported as trading day 2026-09-08 — a day that already had its own closing.
     *
     * The deviation marker must come from the closing's OWN business, i.e. its earliest Bon, not
     * from when the previous closing happened to end.
     */
    @Test
    fun `a closing whose Bons are all from its creation day carries no trading day`() {
        // The previous evening's closing: this is what the next window opens at.
        seedZBon(
            start = LocalDateTime(2026, 7, 13, 8, 0),
            created = LocalDateTime(2026, 7, 13, 21, 37),
            nummer = 1L,
        )
        // Opened by that close, but its only Bon is from the 14th — an ordinary trading day.
        seedZBon(
            start = LocalDateTime(2026, 7, 13, 21, 37),
            created = LocalDateTime(2026, 7, 14, 21, 40),
            nummer = 2L,
            billStart = LocalDateTime(2026, 7, 14, 12, 0),
        )

        val zip =
            runBlocking {
                service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
            }
        val rows = readRows(zip, "cashpointclosing.csv").associateBy { it["Z_NR"] }
        assertEquals(
            "",
            rows["2"]!!["Z_BUCHUNGSTAG"],
            "a closing whose Bons are all from its own day must leave the deviation marker empty",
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
