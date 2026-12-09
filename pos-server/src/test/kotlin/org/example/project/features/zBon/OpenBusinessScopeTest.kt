package org.example.project.features.zBon

import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.zBon.domain.CashScope
import org.example.project.features.zBon.domain.OpenBusinessCheck
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.adminOrNew
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.openBusinessCheck
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Task 13 — [OpenBusinessCheck] scope split by [CashScope].
 *
 * The predicate's two callers have opposite polarity AND, since cash books were introduced,
 * genuinely different scope: `ZBonServiceImpl.createReport` (FISCAL_ONLY) must not let a Tresor
 * entry justify an empty closing, while `ShopInfoServiceImpl.updateShopInfo` (ALL_BOOKS) must
 * still block a Stammdaten edit while a Tresor period is unclosed (DSFinV-K Tz. 3.2, round-7 C9).
 */
@DisplayName("OpenBusinessCheck — scope split by CashScope (Task 13)")
@Tag("testdb")
class OpenBusinessScopeTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    @Test
    fun `an open Tresor entry alone is not fiscal open business`() {
        seedShop()
        seedTresorEntry()

        assertFalse(
            probe { hasOpenBusiness(CashScope.FISCAL_ONLY) },
            "a Tresor entry is not business a Z-Bon can close",
        )
        assertTrue(
            probe { hasOpenBusiness(CashScope.ALL_BOOKS) },
            "an unclosed Tresor period must still block a Stammdaten edit",
        )
    }

    @Test
    fun `blockingBook names the Tresor`() {
        seedShop()
        seedTresorEntry()

        assertEquals(
            "Tresor",
            probe { blockingBook()?.name },
        )
    }

    @Test
    fun `blockingBook is null when everything is closed`() {
        seedShop()

        assertEquals(
            null,
            probe { blockingBook() },
        )
    }

    // ---------------------------------------------------------------- helpers

    private fun <T> probe(block: OpenBusinessCheck.() -> T): T {
        val check = db.seed.openBusinessCheck()
        return db.seed.read { check.block() }
    }

    private fun seedShop(): Long {
        db.seed.adminOrNew()
        return db.seed.shop(shopName = "Alt GmbH").shopId
    }

    /** A Tresor entry: booked on a non-fiscal cash book, not yet swept into any closing. */
    private fun seedTresorEntry(): Long {
        val admin = db.seed.employeeByUsername("admin")
        val shop = db.seed.firstShop()
        val tresor = db.seed.cashBook(shop.shopId, name = "Tresor", isFiscal = false, datevAccount = "1990")
        return db.fiscalRows.kassenbuchHeader(
            shopId = shop.shopId,
            cashBookId = tresor.id,
            employeeId = admin.id,
            entryType = KassenbuchEntryType.CASH_DEPOSIT,
            belegNr = "2026-07-0001",
            belegDatum = "19.07.2026",
            belegtext = "Tresor-Einlage",
            waehrung = "EUR",
            totalAmount = BigDecimal("100.00"),
            currentBalance = BigDecimal("100.00"),
        )
    }
}
