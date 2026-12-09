package org.example.project.features.zBon

import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.zBon.data.service.BoundInstant
import org.example.project.features.zBon.mapper.toResponseDto
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.adminOrNew
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.zBonOpening
import org.example.project.testutils.seed.zBonViews
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * `GET /api/z-bon/{id}` — and the PDF re-render and reprint, which are built from the same
 * [org.example.project.core.domain.dto.report.ZBonDto.ZBonResponseDto] — must show the shop identity
 * the closing was TAKEN under, not today's `shop_info` row (E2E 2026-09-20 Low list).
 *
 * The closing already stores that identity (audit KABS-2, `StammdatenSnapshot`) and the DSFinV-K
 * export already reads it; the response mapper did not, so after a shop edit a historic Z-Bon
 * showed the new address while its export showed the old one.
 */
@DisplayName("Z-Bon response carries the closing's shop snapshot")
@Tag("testdb")
class ZBonShopSnapshotResponseTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    /** A closing written by the real producer, which snapshots the shop's Stammdaten. */
    private fun closingViaProducer(): Long {
        val seed = db.seed
        val admin = seed.adminOrNew()
        val shop =
            seed.shop(
                shopName = "Alt GmbH",
                shopAddress = "Hauptstr. 5",
                shopTaxNumber = "143/815/09876",
            )
        seed.tableWithSession("SNAP")
        val opening = seed.zBonOpening()
        return seed.write { opening.open(admin.id, shop, BoundInstant.unbound(currentTimeStamp())).stored.id }
    }

    /** The shop moves: the four columns the H2 test assigned on the entity, through the shop repository's partial update. */
    private fun moveShop() {
        val shopId = db.seed.firstShop().shopId
        db.seed.write {
            db.seed.repository<ShopInfoRepository>().update(
                shopId,
                ShopInfoDto.UpdateShopInfoRequestDto(
                    shopName = "Neu GmbH",
                    shopAddress = "Neue Allee 99",
                    shopCity = "Neustadt",
                    shopTaxNumber = "999/999/99999",
                ),
            )
        }
    }

    private fun response(id: Long) =
        db.seed.zBonViews().let { views ->
            db.seed.read { checkNotNull(views.load(id, withKassenbuch = false, withTipPayouts = false)).toResponseDto("EUR") }
        }

    @Test
    fun `a snapshotted closing keeps the identity it was taken under after the shop moves`() {
        val id = closingViaProducer()
        moveShop()

        val dto = response(id)

        assertEquals("Alt GmbH", dto.shopName)
        assertEquals("Hauptstr. 5", dto.shopAddress)
        assertEquals("143/815/09876", dto.shopTaxNumber)
    }

    @Test
    fun `a closing without a snapshot falls back to the live shop row`() {
        val admin = db.seed.adminOrNew()
        val shop = db.seed.shop(shopName = "Alt GmbH", shopAddress = "Hauptstr. 5")
        val now = currentTimeStamp()
        val id =
            db.fiscalRows.zBon(
                shopId = shop.shopId,
                employeeId = admin.id,
                startTime = now,
                endTime = now,
                createdAt = now,
                zbonNummer = 1L,
                totalDiscounts = BigDecimal.ZERO,
                adminTip = BigDecimal.ZERO,
                trainingRevenue = BigDecimal.ZERO,
                trainingBillCount = 0,
                refundAmount = BigDecimal.ZERO,
                stornoBillCount = 0,
            )
        moveShop()

        val dto = response(id)

        // Nothing was recorded for this closing, so the live row is the only identity there is.
        assertEquals("Neu GmbH", dto.shopName)
        assertEquals("Neue Allee 99", dto.shopAddress)
        assertEquals("Neustadt", dto.shopCity)
    }
}
