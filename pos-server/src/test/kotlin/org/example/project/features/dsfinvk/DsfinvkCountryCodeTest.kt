package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.infrastructure.errors.PosException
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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Round-3 STAM-6: LOC_LAND / stamm_abschluss.LAND must be a real ISO 3166 ALPHA-3 code.
 * Common German-language country names are recognized; an unrecognizable value FAILS the
 * export loudly instead of silently masquerading as DEU (which corrupts the master data).
 */
@Tag("testdb")
@DisplayName("DSFinV-K country-code mapping (round-3 STAM-6)")
class DsfinvkCountryCodeTest {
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

    private fun seed(country: String) =
        run {
            val admin = db.seed.admin()
            val shop = db.seed.firstShopOrNull() ?: db.seed.shop(shopCountry = country)
            db.fiscal.update("shop_info", "shop_id", shop.shopId, arrayOf("shop_country" to country))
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
            val tws = db.seed.tableSession("CC1")
            val session = tws.sessionId
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "CC-1",
                billAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("10.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )
        }

    private fun export(): ByteArray =
        runBlocking {
            service.generateExport(DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"))
        }

    private fun locLand(zip: ByteArray): String {
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name.substringAfterLast('/') == "location.csv") {
                    val lines =
                        zis
                            .readBytes()
                            .decodeToString()
                            .split("\r\n")
                            .filter { it.isNotBlank() }
                    val header = lines.first().split(";")
                    val idx = header.indexOfFirst { it.trim('"') == "LOC_LAND" }
                    return lines[1].split(";")[idx].trim('"')
                }
                entry = zis.nextEntry
            }
        }
        error("location.csv not found")
    }

    @Test
    fun `a recognized German country name maps to its ISO ALPHA-3 code`() {
        seed("Deutschland")
        assertEquals("DEU", locLand(export()))
    }

    @Test
    fun `an unrecognizable country value fails the export`() {
        seed("Narnia")
        val ex = assertFailsWith<PosException> { export() }
        assertTrue(
            ex.message!!.contains("Narnia") || ex.message!!.contains("recognizable"),
            "export must fail loudly on bad country master data; got: ${ex.message}",
        )
        Unit
    }

    /**
     * m16: the fall-through accepted "any three letters" as a valid alpha-3 code, so a typo like
     * "XYZ" was stamped verbatim onto LAND / LOC_LAND for every Kassenabschluss — indistinguishable
     * in the export from a real code, and never caught the way the 6-letter "Narnia" is. LAND must
     * be a genuine ISO 3166-1 alpha-3 country.
     */
    @Test
    fun `a three-letter non-country fails the export`() {
        seed("XYZ")
        val ex = assertFailsWith<PosException> { export() }
        assertTrue(
            ex.message!!.contains("XYZ") || ex.message!!.contains("recognizable"),
            "a 3-letter string that is not an ISO country must fail like any other bad value; " +
                "got: ${ex.message}",
        )
        Unit
    }

    /** A real, less-common alpha-3 the lookup table does not enumerate must still pass. */
    @Test
    fun `an uncommon but real alpha-3 code is accepted`() {
        seed("JPN")
        assertEquals("JPN", locLand(export()))
    }
}
