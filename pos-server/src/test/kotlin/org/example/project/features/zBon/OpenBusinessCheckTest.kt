package org.example.project.features.zBon

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.core.error.PosErrorCode
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.zBon.domain.CashScope
import org.example.project.features.zBon.domain.OpenBusinessCheck
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.adminOrNew
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.openBusinessCheck
import org.example.project.testutils.seed.shopInfoService
import org.example.project.testutils.seed.zbon.HeaderSpec
import org.example.project.testutils.seed.zbon.LegacyOpenBusinessSql
import org.example.project.testutils.seed.zbon.headerRow
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Round-7 C9 — [OpenBusinessCheck] reasoned only over bills, so a booked Kassenbuch Vorgang
 * (Privateinlage, Barausgabe, Geldtransit …) did not count as open business.
 *
 * DSFinV-K Tz. 3.2 (p.23): „Werden Änderungen an den … Stammdaten vorgenommen, ist zuvor
 * automatisch ein Abschluss zu erstellen." A Kassenbuch entry is recorded cash movement under the
 * Stammdaten identity in force when it was booked, exactly as a bill is. Pre-fix, a shop that had
 * booked only Kassenbuch entries since its last closing could rewrite its fiscal identity with no
 * Kassenabschluss, and that turnover would then export under the new identity.
 *
 * The predicate has **two callers with opposite polarity**, so every test here fixes one of them:
 *
 *  * `ShopInfoServiceImpl.updateShopInfo` refuses a fiscal edit while something IS open, and
 *  * `ZBonServiceImpl.createReport` refuses a closing while NOTHING is open
 *    (covered by `ZBonCreateReportKassenbuchOnlyTest`, which needs the HTTP stack).
 *
 * **The predicate is `isLocked == false`, not `zBonId == null`.** Both columns are written in the
 * same sweep in `ZBonServiceImpl.createReport` and are equivalent in practice, but `isLocked` is
 * the flag the closing itself asserts as its own post-condition (`unLockedCount > 0` → reject).
 * That post-condition is what makes the KB predicate need **no time window**: a successful closing
 * leaves zero unlocked entries anywhere, so any unlocked entry is necessarily younger than the
 * last closing. Bills need the explicit `startTime > previousEnd` window precisely because an
 * unassigned pre-boundary bill IS reachable there (a data defect for the repair endpoint), and
 * treating it as open business would deadlock both callers.
 */
@DisplayName("OpenBusinessCheck — Kassenbuch entries are open business (C9)")
@Tag("testdb")
class OpenBusinessCheckTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    private fun <T> tx(block: () -> T): T = db.seed.write(block)

    private fun openBusiness(): OpenBusinessCheck = db.seed.openBusinessCheck()

    private fun lock(headerId: Long) = db.seed.rows.update("kassenbuch_header", mapOf("is_locked" to true), mapOf("id" to headerId))

    // ------------------------------------------------------------ the predicate

    @Test
    fun `an unlocked Kassenbuch entry is open business`() {
        seedShop()
        seedKassenbuchEntry()

        assertTrue(
            openBusiness().let { c -> tx { c.hasOpenBusiness(CashScope.ALL_BOOKS) } },
            "a booked Kassenbuch Vorgang not yet swept into a Kassenabschluss is open business",
        )
    }

    @Test
    fun `a locked Kassenbuch entry is NOT open business`() {
        seedShop()
        val id = seedKassenbuchEntry()
        lock(id)

        assertFalse(
            openBusiness().let { c -> tx { c.hasOpenBusiness(CashScope.ALL_BOOKS) } },
            "an entry already swept into a closing must not keep the shop permanently open",
        )
    }

    @Test
    fun `an empty cash book with no bills is NOT open business`() {
        seedShop()

        assertFalse(
            openBusiness().let { c -> tx { c.hasOpenBusiness(CashScope.ALL_BOOKS) } },
            "widening the predicate must not make every shop permanently open",
        )
    }

    @Test
    fun `an unassigned bill is still open business`() {
        // The bill arm must survive the widening untouched.
        seedShop()
        seedOpenBill()

        assertTrue(openBusiness().let { c -> tx { c.hasOpenBusiness(CashScope.ALL_BOOKS) } })
    }

    // ----------------------------------------------- record check vs base's entity check

    @Test
    fun `record check equals entity check for each scope`() {
        val shopId = seedShop()
        val record = openBusiness()
        val legacy = LegacyOpenBusinessSql(db.sql)
        val states = mutableListOf<String>()

        fun same(state: String) {
            states += state
            CashScope.entries.forEach { scope ->
                assertEquals(
                    legacy.hasOpenBusiness(scope),
                    tx { record.hasOpenBusiness(scope) },
                    "$state, $scope",
                )
            }
            val book = tx { record.blockingBook() }
            assertEquals(legacy.blockingBook()?.first, book?.id, "$state, blockingBook")
            assertEquals(legacy.blockingBook()?.second, book?.name, "$state, blockingBook name")
        }

        same("nothing booked")
        val tresorEntry = seedKassenbuchEntry(tresorName = "Tresor")
        same("an unlocked Tresor entry")
        assertEquals(listOf(false, true), tx { listOf(record.hasOpenBusiness(CashScope.FISCAL_ONLY), record.hasOpenBusiness(CashScope.ALL_BOOKS)) })
        val fiscalEntry = seedKassenbuchEntry()
        same("an unlocked Tresor and Ladenkasse entry")
        lock(tresorEntry)
        same("only the Ladenkasse entry unlocked")
        lock(fiscalEntry)
        same("every entry locked")
        seedOpenBill()
        same("an unassigned bill, no closing")
        assertTrue(tx { record.hasOpenBusiness(CashScope.FISCAL_ONLY) })

        // A closing ending after the bill started: the bill is pre-boundary, so no longer open business.
        val now = currentTimeStamp()
        val admin = db.seed.employeeByUsername("admin").id
        val shop = shopId
        db.fiscalRows.zBonOver(shop, admin, start = now.shifted(-120), end = now.shifted(60), nummer = 1)
        same("the bill before the last closing's end")
        assertFalse(tx { record.hasOpenBusiness(CashScope.FISCAL_ONLY) })

        // Two shops tie on the highest Z-Nr: the lower id is the boundary (base's maxByOrNull over id order).
        val other = db.seed.shop(shopName = "Zweitladen").shopId
        db.fiscalRows.zBonOver(shop, admin, start = now.shifted(-60), end = now.shifted(-30), nummer = 2)
        db.fiscalRows.zBonOver(other, admin, start = now.shifted(-60), end = now.shifted(120), nummer = 2)
        same("two shops tie on Z-Nr 2, the lower id ends before the bill")
        assertTrue(tx { record.hasOpenBusiness(CashScope.FISCAL_ONLY) }, "the lower-id closing of the tie is the boundary")

        assertEquals(8, states.size, "every state was compared")
    }

    // -------------------------------------------- ShopInfo direction (blocks the edit)

    @Test
    fun `a fiscal shop edit is rejected while only a Kassenbuch entry is open`() {
        val shopId = seedShop()
        seedKassenbuchEntry()

        val ex =
            assertFailsWith<PosException> {
                runBlocking {
                    db.seed.shopInfoService().updateShopInfo(
                        employeeId = adminId(),
                        shopId = shopId,
                        request = ShopInfoDto.UpdateShopInfoRequestDto(shopName = "Neu GmbH"),
                    )
                }
            }
        assertEquals(PosErrorCode.SHOP_INFO_CLOSING_REQUIRED, ex.code)
        assertEquals(
            "Alt GmbH",
            shopName(shopId),
            "the rejected edit must not have been applied",
        )
        Unit
    }

    @Test
    fun `a fiscal shop edit is allowed once the Kassenbuch entry is locked`() {
        val shopId = seedShop()
        val id = seedKassenbuchEntry()
        lock(id)

        runBlocking {
            db.seed.shopInfoService().updateShopInfo(
                employeeId = adminId(),
                shopId = shopId,
                request = ShopInfoDto.UpdateShopInfoRequestDto(shopName = "Neu GmbH"),
            )
        }
        assertEquals("Neu GmbH", shopName(shopId))
    }

    @Test
    fun `a Stammdaten edit blocked by a Tresor names the Kassensturz, not a Z-Bon (T9-11)`() {
        // A Z-Bon locks only the Ladenkasse. Telling the operator to "create a Z-Bon" for an open
        // Tresor sent them to an action that cannot clear the block.
        val shopId = seedShop()
        seedKassenbuchEntry(tresorName = "Tresor")

        val ex =
            assertFailsWith<PosException> {
                runBlocking {
                    db.seed.shopInfoService().updateShopInfo(
                        employeeId = adminId(),
                        shopId = shopId,
                        request = ShopInfoDto.UpdateShopInfoRequestDto(shopName = "Neu GmbH"),
                    )
                }
            }
        assertEquals(PosErrorCode.SHOP_INFO_CLOSING_REQUIRED, ex.code)
        assertTrue(ex.message!!.contains("Kassensturz of 'Tresor'"), ex.message)
        assertFalse(ex.message!!.contains("(Z-Bon) first"), ex.message)
    }

    // ---------------------------------------------------------------- helpers

    private fun LocalDateTime.shifted(minutes: Int): LocalDateTime = (toInstant(TimeZone.UTC) + minutes.minutes).toLocalDateTime(TimeZone.UTC)

    private fun shopName(shopId: Long): String =
        db.seed.read {
            db.seed
                .repository<ShopInfoRepository>()
                .findById(shopId)!!
                .shopName
        }

    private fun seedShop(): Long {
        db.seed.adminOrNew()
        return db.seed.shop(shopName = "Alt GmbH").shopId
    }

    private fun adminId(): String =
        db.seed
            .adminOrNew()
            .id
            .toString()

    /** One ordinary operator-booked Kassenbuch Vorgang, not yet swept into any closing. */
    private fun seedKassenbuchEntry(tresorName: String? = null): Long {
        val admin = db.seed.employeeByUsername("admin").id
        val shop = db.seed.firstShop().shopId
        val book =
            tresorName?.let { db.seed.cashBook(shop, it, isFiscal = false, datevAccount = "1010").id }
                ?: db.seed.fiscalBook(shop).id
        return db.headerRow(
            shop,
            book,
            admin,
            HeaderSpec("2026-07-0001", "19.07.2026", "Privateinlage", BigDecimal("100.00"), BigDecimal("100.00"), createdAt = currentTimeStamp()),
        )
    }

    private fun seedOpenBill() {
        val admin = db.seed.employeeByUsername("admin").id
        val tws = db.seed.tableWithSession("OPEN")
        val now = currentTimeStamp()
        db.fiscalRows.bill(
            employeeId = admin,
            tableSessionId = tws.sessionId,
            billNumber = "OPEN-1",
            billAmount = BigDecimal("10.00"),
            paidAmount = BigDecimal("10.00"),
            tips = BigDecimal.ZERO,
            startTime = now,
            endTime = now,
        )
    }
}
