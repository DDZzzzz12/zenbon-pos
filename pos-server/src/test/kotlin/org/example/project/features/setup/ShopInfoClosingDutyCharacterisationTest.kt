package org.example.project.features.setup

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.core.error.PosErrorCode
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.shopInfoService
import org.example.project.testutils.seed.platform.zBon
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Characterisation of the DSFinV-K Tz. 3.2 closing duty of `ShopInfoServiceImpl.updateShopInfo`
 * (KABS-2, round-6 C5): refusal while business is open, freeze of the pre-edit Stammdaten onto
 * un-snapshotted closings BEFORE the row update, narrowness (non-fiscal edits), and ordering
 * (no partial effects after a refusal). Written before the guard was extracted into a port. On TestDb.
 */
@Tag("testdb")
@DisplayName("ShopInfo — closing duty characterisation")
class ShopInfoClosingDutyCharacterisationTest {
    private lateinit var db: TestDbScope
    private lateinit var admin: EmployeeRecord
    private var shop = 0L

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() = db.close()

    private fun service() = newService()

    private fun adminId(): String = admin.id.toString()

    private fun seedShop(): Long {
        admin = db.seed.admin()
        shop = db.seed.shop(shopName = "Alt GmbH", shopAddress = "Hauptstr. 5").shopId
        return shop
    }

    /** A closing whose Stammdaten were never snapshotted (a fiscal fixture: the closing itself always snapshots). */
    private fun seedClosingWithoutSnapshot(): Long {
        val now = currentTimeStamp()
        return db.seed.zBon(shop, admin.id, now, now, nummer = 1L, createdAt = now)
    }

    /** One unlocked Kassenbuch entry in the fiscal book — open business in ALL_BOOKS scope. */
    private fun seedOpenKassenbuchEntry(): Long = db.seed.fundCashBook(shop, admin.id, "100.00")

    private fun update(
        shopId: Long,
        request: ShopInfoDto.UpdateShopInfoRequestDto,
    ) = runBlocking { service().updateShopInfo(adminId(), shopId, request) }

    private fun shopColumn(
        id: Long,
        column: String,
    ) = db.sql.string("SELECT $column FROM shop_info WHERE shop_id = ?", id)

    private fun shopName(id: Long) = shopColumn(id, "shop_name")

    private fun firstClosing(column: String) = db.sql.strings("SELECT $column FROM zbon ORDER BY zbon_id").first()

    private fun stammName() = firstClosing("stamm_name")

    @Test
    fun `test_shop_info_fiscal_edit_refused_while_business_open_exact_error`() {
        val shopId = seedShop()
        seedOpenKassenbuchEntry()

        val ex =
            assertFailsWith<PosException> {
                update(shopId, ShopInfoDto.UpdateShopInfoRequestDto(shopName = "Neu GmbH"))
            }
        assertEquals(PosErrorCode.SHOP_INFO_CLOSING_REQUIRED, ex.code)
        assertEquals(HttpStatusCode.Conflict, ex.httpStatus)
        assertEquals(
            "Fiscally relevant shop master data cannot be changed while cash book " +
                "'${db.seed.fiscalBook(shopId).name}' " +
                "has an unclosed period. Create a Kassenabschluss (Z-Bon) first — DSFinV-K Tz. 3.2.",
            ex.message,
        )
    }

    @Test
    fun `test_shop_info_fiscal_edit_freezes_old_values_before_row_update`() {
        val shopId = seedShop()
        seedClosingWithoutSnapshot()

        update(shopId, ShopInfoDto.UpdateShopInfoRequestDto(shopName = "Neu GmbH", shopAddress = "Neumarkt 12"))

        assertEquals("Alt GmbH", stammName(), "snapshot carries the OLD name")
        assertEquals("Hauptstr. 5", firstClosing("stamm_strasse"))
        assertEquals("Neu GmbH", shopName(shopId), "row carries the NEW name")
    }

    @Test
    fun `test_shop_info_non_fiscal_edit_skips_check_and_freeze`() {
        val shopId = seedShop()
        seedClosingWithoutSnapshot()
        seedOpenKassenbuchEntry()

        update(shopId, ShopInfoDto.UpdateShopInfoRequestDto(logoUrl = "/logo/new.png", shopPhone = "0351 999"))

        assertEquals("/logo/new.png", shopColumn(shopId, "logo_url"))
        assertNull(stammName(), "no freeze for a non-fiscal edit")
    }

    /**
     * Pins "no partial effects after a refusal". It cannot distinguish check-then-freeze from
     * freeze-then-check: the whole update runs in ONE dbQuery, so a freeze made before the throw
     * would be rolled back and is invisible here. That order is pinned by code structure
     * (FiscalShopIdentityGuard.beforeUpdate) and review only.
     */
    @Test
    fun `test_shop_info_refusal_precedes_freeze_and_update`() {
        val shopId = seedShop()
        seedClosingWithoutSnapshot()
        seedOpenKassenbuchEntry()

        val ex =
            assertFailsWith<PosException> {
                update(shopId, ShopInfoDto.UpdateShopInfoRequestDto(shopName = "Neu GmbH", shopAddress = "Neumarkt 12"))
            }
        assertEquals(PosErrorCode.SHOP_INFO_CLOSING_REQUIRED, ex.code)
        assertNull(stammName(), "a refused edit must not freeze any snapshot")
        assertEquals("Alt GmbH", shopName(shopId), "a refused edit must not change the row")
        assertEquals("Hauptstr. 5", shopColumn(shopId, "shop_address"))
    }

    @Test
    fun `test_shop_info_resubmitting_current_fiscal_values_neither_checks_nor_freezes`() {
        val shopId = seedShop()
        seedClosingWithoutSnapshot()
        seedOpenKassenbuchEntry()

        update(shopId, ShopInfoDto.UpdateShopInfoRequestDto(shopName = "Alt GmbH", logoUrl = "/l.png"))

        assertNull(stammName())
        assertEquals("/l.png", shopColumn(shopId, "logo_url"))
    }

    private fun newService() = db.shopInfoService()
}
