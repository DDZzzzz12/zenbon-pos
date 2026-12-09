package org.example.project.features.setup

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.testutils.seed.TestDbScope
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
import kotlin.test.assertNull

/**
 * `ConfigKey.DATEV_AR_SAMMELDEBITOR` holds the Sammeldebitor Personenkonto used by the AR
 * (Ausgangsrechnungen) DATEV export (slice 4d). It is a plain string setting — like
 * `CASH_BOOK_TRANSFER_TARGET` — not a field nested inside `DATEV_XML_CONFIG`, so the round trip
 * goes through `ShopConfigurationManager.getDatevArSammeldebitor()` directly against the stored
 * key, not through `getJsonObject(ConfigKey.DATEV_XML_CONFIG)`.
 */
@Tag("testdb")
@DisplayName("ShopConfigurationManager — DATEV_AR_SAMMELDEBITOR round-trips")
class DatevArSammeldebitorConfigTest {
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        GlobalContext.getOrNull()?.let { GlobalContext.stopKoin() }
        db = TestDbScope.open()
        // ShopConfigurationManager is a KoinComponent — it resolves ConfigurationRepository via
        // `by inject()`. With no Koin running every read throws and is
        // swallowed, which would make this test green against a broken implementation.
        startKoin { modules(serializationModule, reposModuleOn { db.engine }) }
        clearShopConfigurationCache()
    }

    @AfterEach
    fun teardown() {
        // Process-global state: the manager caches for 30 minutes, so a config loaded from this
        // test's throwaway database would otherwise stay visible to every later test class in
        // the same JVM.
        clearShopConfigurationCache()
        stopKoin()
        db.close()
    }

    /** Nulls the manager's private 30-minute cache; it exposes no public invalidation. */
    @Suppress("UNCHECKED_CAST")
    private fun clearShopConfigurationCache() {
        val field = ShopConfigurationManager::class.java.getDeclaredField("cachedConfig")
        field.isAccessible = true
        (field.get(ShopConfigurationManager) as AtomicReference<Any?>).set(null)
    }

    private fun createShop(): Long =
        db.seed.write {
            db.seed
                .repository<ShopInfoRepository>()
                .create(
                    ShopInfoDto.CreateShopInfoRequestDto(
                        shopName = "Testshop",
                        shopAddress = "Teststrasse 1",
                        shopCity = "Berlin",
                        zipCode = 10115,
                        shopCountry = "Germany",
                        shopPhone = "030-1",
                        shopTimezone = "Europe/Berlin",
                    ),
                ).shopId
        }

    @Test
    fun `an unconfigured Sammeldebitor reads back as null`() =
        runBlocking {
            createShop()

            assertNull(
                ShopConfigurationManager.getDatevArSammeldebitor(),
                "no Sammeldebitor was ever set, so the getter must not invent one",
            )
        }

    @Test
    fun `a configured Sammeldebitor round-trips through ShopConfigurationManager`() =
        runBlocking {
            val shopId = createShop()

            db.seed.setting(shopId, ConfigKey.DATEV_AR_SAMMELDEBITOR, "10000")
            clearShopConfigurationCache()

            assertEquals(
                "10000",
                ShopConfigurationManager.getDatevArSammeldebitor(),
                "the stored Personenkonto must be readable back unchanged",
            )
        }

    @Test
    fun `a blank stored Sammeldebitor reads back as null`() =
        runBlocking {
            val shopId = createShop()

            db.seed.setting(shopId, ConfigKey.DATEV_AR_SAMMELDEBITOR, "")
            clearShopConfigurationCache()

            assertNull(
                ShopConfigurationManager.getDatevArSammeldebitor(),
                "a blank stored value means unconfigured, matching consultantNumber/clientNumber semantics",
            )
        }
}
