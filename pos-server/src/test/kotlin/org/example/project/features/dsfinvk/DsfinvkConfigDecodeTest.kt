package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.rawSetting
import org.example.project.testutils.seed.tableSession
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Round-3 STAM-5b: the KASSEN_MELDUNG_CONFIG holds the § 146a-Meldung identity and the KASSE_SERIENNR
 * used as every file's Z_KASSE_ID join key. An ABSENT config row is register-sanctioned — the export
 * may fall back to a fabricated "SN-<shopId>" serial. But a row that EXISTS yet cannot be decoded must
 * NOT silently swap in that fabricated serial (it would corrupt the fiscal identity); the export must
 * fail loudly instead.
 */
@Tag("testdb")
@DisplayName("DSFinV-K generateExport — Kassenmeldung config decode failure vs absent (STAM-5b)")
class DsfinvkConfigDecodeTest {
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

    /** Seeds a minimal exportable closing (one ZBon + one paid Bill) against the given shop. */
    private fun seedClosing(shop: ShopInfoRecord) {
        val admin = db.seed.admin()
        val tws = db.seed.tableSession("CFG1")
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
        val session = tws.sessionId
        db.fiscal.bill(
            employeeId = admin.id,
            tableSessionId = session,
            billNumber = "CFG-1",
            billAmount = BigDecimal("10.00"),
            paidAmount = BigDecimal("10.00"),
            tips = BigDecimal.ZERO,
            startTime = now,
            endTime = now,
            zBonId = zBon,
        )
    }

    private val request = DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01")

    @Test
    fun `corrupt KASSEN_MELDUNG_CONFIG - generateExport fails loudly`() {
        val shop = run { db.seed.shop(shopTaxNumber = "12345/67890", ustIdNr = null) }
        seedClosing(shop)
        // Seed a config ROW whose stored value cannot be decoded into KassenMeldungConfigDto.
        // getSettingAsString returns the raw "{not valid json" primitive content; decoding it throws.
        db.seed.rawSetting(shop.shopId, ConfigKey.KASSEN_MELDUNG_CONFIG, JsonPrimitive("{not valid json").toString())

        val ex =
            assertFailsWith<PosException> {
                runBlocking { service.generateExport(request) }
            }
        assertTrue(
            ex.message?.contains("cannot be decoded") == true &&
                ex.message?.contains("KASSE_SERIENNR") == true,
            "message must explain the config could not be decoded; got: ${ex.message}",
        )
    }

    @Test
    fun `absent KASSEN_MELDUNG_CONFIG - generateExport succeeds with SN fallback`() {
        val shop = run { db.seed.shop(shopTaxNumber = "12345/67890", ustIdNr = null) }
        seedClosing(shop)
        // No config row seeded — the register-sanctioned SN-<shopId> fallback applies.

        val zip = runBlocking { service.generateExport(request) }
        assertTrue(zip.isNotEmpty(), "export ZIP must not be empty when config is simply absent")
    }

    @Test
    fun `KASSE_SERIENNR containing a slash or underscore fails the export (m13)`() {
        // Anhang E p. 71: „Aus technischen Gründen dürfen weder Slash („/") noch Unterstriche
        // („_") in der Seriennummer der Kasse verwendet werden." The same operator value is
        // emitted BOTH as Z_KASSE_ID — the join key across every file — and as KASSE_SERIENNR, so
        // a banned character corrupts every join in the package. The default generator is safe;
        // this guards the value the export actually emits, wherever it came from (a restored
        // hand-edited backup, a future edit endpoint, direct DB manipulation).
        val shop = run { db.seed.shop(shopTaxNumber = "12345/67890", ustIdNr = null) }
        seedClosing(shop)
        db.seed.rawSetting(shop.shopId, ConfigKey.KASSEN_MELDUNG_CONFIG, """{"kasseSeriennr":"POS_1/A"}""")

        val ex =
            assertFailsWith<PosException> {
                runBlocking { service.generateExport(request) }
            }
        assertTrue(
            ex.message?.contains("KASSE_SERIENNR") == true &&
                (ex.message?.contains("/") == true || ex.message?.contains("_") == true),
            "message must name KASSE_SERIENNR and the banned character; got: ${ex.message}",
        )
    }

    @Test
    fun `valid KASSEN_MELDUNG_CONFIG - generateExport succeeds`() {
        val shop = run { db.seed.shop(shopTaxNumber = "12345/67890", ustIdNr = null) }
        seedClosing(shop)
        db.seed.rawSetting(shop.shopId, ConfigKey.KASSEN_MELDUNG_CONFIG, """{"kasseSeriennr":"TSE-SERIAL-001"}""")

        val zip = runBlocking { service.generateExport(request) }
        assertTrue(zip.isNotEmpty(), "export ZIP must not be empty for a decodable config")
    }
}
