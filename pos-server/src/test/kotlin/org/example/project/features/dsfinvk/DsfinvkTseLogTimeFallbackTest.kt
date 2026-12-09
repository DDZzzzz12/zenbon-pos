package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.adminOrNew
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.firstShopOrNull
import org.example.project.testutils.seed.tableSession
import org.example.project.utils.formatter.TimeProvider
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.registerTimeProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.time.Clock

/**
 * STAM-2/TSER-10 (round 3): the server-clock fallback for TSE_TA_START/TSE_TA_ENDE converts a
 * `startTime`/`endTime` LocalDateTime — written via currentTimeStamp() in the SHOP zone — to an
 * epoch instant. Interpreting that shop-local wall time as UTC shifted the emitted instant by the
 * UTC offset (+1/+2h for Europe/Berlin) while still stamping the value with a `Z` designator. The
 * fallback must convert with the write zone (getTimeZone()) so the exported `Z` instant is truthful.
 */
@Tag("testdb")
@DisplayName("DSFinV-K TSE log-time fallback converts with the write zone (STAM-2/TSER-10)")
class DsfinvkTseLogTimeFallbackTest {
    private lateinit var db: FiscalTestDb

    private val service by lazy { db.seed.dsfinvkExportService() }

    private val berlin = TimeZone.of("Europe/Berlin")

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
        // Shop timezone = Europe/Berlin. startTime/endTime are written in this zone via
        // currentTimeStamp(); the export fallback must read them back in the same zone.
        registerTimeProvider(
            object : TimeProvider {
                override fun now(): LocalDateTime = Clock.System.now().toLocalDateTime(berlin)

                override fun getTimeZone(): TimeZone = berlin
            },
        )
    }

    @AfterEach
    fun teardown() {
        registerTimeProvider(TimeProvider.SYSTEM_DEFAULT)
        db.close()
    }

    private fun seedBill(
        number: String,
        tse: Long,
    ): Long =
        run {
            val admin =
                db.seed.adminOrNew()
            val shop =
                db.seed.firstShopOrNull() ?: db.seed.shop()
            val zBon =
                db.sql.longs("SELECT zbon_id FROM zbon ORDER BY zbon_id LIMIT 1").firstOrNull()
                    ?: db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 1L)
            val tws = db.seed.tableSession("FBK-$number")
            val session = tws.sessionId
            val now = currentTimeStamp()
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = number,
                billAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("10.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
                tseTransactionId = tse,
                tseSigningStatus = TseSigningStatus.SIGNED,
            )
        }

    /**
     * A NORMAL-mode transaction with NO device log times (tseStartTimestamp/tseTimestamp null),
     * forcing both TSE_TA_START and TSE_TA_ENDE onto the server-clock fallback. startTime/endTime
     * are shop-local wall times (14:00 / 15:00 CEST).
     */
    private fun seedTseNoDeviceLogTimes(): Long =
        run {
            db.fiscal.tseTransaction(
                transactionNumber = 42L,
                signatureCounter = 7L,
                signature = "c2ln",
                signatureAlgorithm = "ecdsa-plain-SHA256",
                publicKey = "cHVibGljLWtleQ==",
                tseSerialNumber = "AB0912CD".repeat(8),
                clientId = "POS-1",
                processType = "Kassenbeleg-V1",
                processDataHash = "hash",
                startTime = LocalDateTime(2026, 7, 15, 14, 0, 0),
                endTime = LocalDateTime(2026, 7, 15, 15, 0, 0),
                tseStartTimestamp = null,
                tseTimestamp = null,
                tseMode = TseMode.NORMAL,
            )
        }

    private fun export(): ByteArray =
        runBlocking {
            service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
        }

    @Test
    fun `server-clock fallback interprets shop-local start-end as Berlin, emits truthful UTC Z instant`() {
        val tse = seedTseNoDeviceLogTimes()
        val billId = seedBill("9101", tse)

        val row = readRows(export(), "transactions_tse.csv").single { it["BON_ID"] == "B-$billId" }

        // 14:00 CEST (UTC+2) == 12:00 UTC. Previously exported (buggy) as 14:00:00.000Z.
        assertEquals("2026-07-15T12:00:00.000Z", row["TSE_TA_START"])
        // 15:00 CEST (UTC+2) == 13:00 UTC.
        assertEquals("2026-07-15T13:00:00.000Z", row["TSE_TA_ENDE"])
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
