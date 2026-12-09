package org.example.project.features.setup

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.setup.InitialSetupDto
import org.example.project.core.domain.enums.setup.SetupSteps
import org.example.project.features.kassenbuch.data.service.CashBookServiceImpl
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.testutils.seed.BootDefaults
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.initialSetupService
import org.example.project.testutils.seed.platform.operationAuditor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals

/**
 * A fresh install must list the fiscal Ladenkasse from the moment the shop exists.
 *
 * The `cash_book` row used to be created lazily — the first time a sale, a Z-Bon or a Kassenbuch
 * read asked for the fiscal book — so the back office's **Kassen verwalten** list on a fresh install
 * showed only a book the operator had added themselves (E2E 2026-09-20 observation). A fresh install
 * baselines Flyway without running V84's INSERT, so the seed has to live in code: the setup wizard's
 * shop step, plus an idempotent heal on every boot for shops set up before this fix.
 */
@Tag("testdb")
@DisplayName("The fiscal Ladenkasse exists as soon as the shop does")
class FiscalCashBookSeededTest {
    private lateinit var db: TestDbScope
    private val setupService by lazy { db.initialSetupService() }

    private val bookService by lazy {
        CashBookServiceImpl(
            books = db.seed.repository(),
            kassenbuch = db.seed.repository(),
            shops = db.seed.repository(),
            terminals = db.seed.repository(),
            configManager = ShopConfigurationManager,
            auditor = db.operationAuditor(),
            tx = db.engine.transactor,
        )
    }

    @BeforeEach
    fun setup() {
        // ShopConfigurationManager resolves its repository through Koin (see InitialSetupCurrencyTest).
        GlobalContext.getOrNull()?.let { GlobalContext.stopKoin() }
        db = TestDbScope.open()
        startKoin { modules(serializationModule, reposModuleOn { db.engine }) }
        clearShopConfigurationCache()
    }

    @AfterEach
    fun teardown() {
        clearShopConfigurationCache()
        stopKoin()
        db.close()
    }

    @Suppress("UNCHECKED_CAST")
    private fun clearShopConfigurationCache() {
        val field = ShopConfigurationManager::class.java.getDeclaredField("cachedConfig")
        field.isAccessible = true
        (field.get(ShopConfigurationManager) as AtomicReference<Any?>).set(null)
    }

    private fun fiscalBookCount(): Long = db.sql.long("SELECT COUNT(*) FROM cash_book WHERE is_fiscal = TRUE")

    /** What `BootSeeds.bootstrapInitialData` seeds on every boot, on this test's engine (the fiscal book among it). */
    private fun boot() = BootDefaults.seed(db.engine)

    @Test
    fun `the setup wizard's shop step creates the Ladenkasse, so the first listing shows it`() {
        runBlocking {
            setupService.executeSetupStep(
                InitialSetupDto.InitialSetupRequestDto(
                    setupStep = SetupSteps.SHOP_SETUP,
                    data =
                        InitialSetupDto.ShopSetupRequestDto(
                            shopName = "Testshop",
                            shopAddress = "Teststrasse 1",
                            shopCity = "Berlin",
                            zipCode = 10115,
                            shopPhone = "+49 30 1234567",
                            currencyCode = "EUR",
                        ),
                ),
            )
        }

        // Read straight from the table first: CashBookServiceImpl.list() does not create books, but
        // asserting on the raw row keeps this independent of any read path that might.
        assertEquals(1L, fiscalBookCount(), "the shop step must leave exactly one fiscal cash book")
        val account = db.sql.string("SELECT datev_account FROM cash_book WHERE is_fiscal = TRUE")
        assertEquals("1000", account, "the Ladenkasse books to DATEV account 1000")

        val listed = runBlocking { bookService.list() }
        assertEquals(listOf("Ladenkasse" to true), listed.map { it.name to it.isFiscal })
    }

    @Test
    fun `bootstrap heals a shop that has no fiscal book, and is idempotent`() {
        // A shop created without the wizard — the state of an install set up before this fix.
        db.seed.shop()
        assertEquals(0L, fiscalBookCount(), "precondition: nothing has asked for the fiscal book yet")

        boot()
        boot()

        assertEquals(1L, fiscalBookCount(), "every boot ensures the book, and never adds a second one")
    }

    @Test
    fun `a shop with a fiscal book gets no second one on boot`() {
        // The first shop's book comes from another writer (the entity seed), before any boot ran.
        val seeded = db.seed.shop()
        val seededBookId = db.seed.fiscalBook(seeded.shopId).id
        db.seed.shop()

        boot()
        val afterFirstBoot = fiscalBooksByShop()
        assertEquals(2, afterFirstBoot.size, "precondition: the first boot gives each shop its fiscal book")
        assertEquals(listOf(1, 1), afterFirstBoot.values.map { it.size }, "one fiscal book per shop")
        assertEquals(listOf(seededBookId), afterFirstBoot[seeded.shopId], "the boot reuses the book the shop already had")

        boot()

        assertEquals(afterFirstBoot, fiscalBooksByShop(), "the second boot keeps each shop's book and adds none")
    }

    private fun fiscalBooksByShop(): Map<Long, List<Long>> =
        db.sql
            .rows("SELECT shop_id, id FROM cash_book WHERE is_fiscal = TRUE ORDER BY id")
            .groupBy({ (it["shop_id"] as Number).toLong() }, { (it["id"] as Number).toLong() })
}
