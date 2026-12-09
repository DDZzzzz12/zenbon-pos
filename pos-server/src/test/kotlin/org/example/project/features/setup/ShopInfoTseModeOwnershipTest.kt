package org.example.project.features.setup

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.data.repository.ConfigurationRepositoryImpl
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * TSE mode is owned by [ConfigKey.TSE_CONFIG] (as `TseConfigDto.TseConfig.mode`), NOT by
 * `shop_info`. The `shop_info.tse_mode` column existed only pre-Flyway — added in `186d11f82`,
 * deleted in `6a2b57d52` with a `TseMode.MOCK` default that no longer exists as an enum constant.
 * No Flyway migration ever created it.
 *
 * What outlived the column was `UpdateShopInfoRequestDto.tseMode` plus its `hasChanges()` term.
 * That combination made `PUT /api/shop-info/{id}` answer 200 to a TSE-mode-only body — the guard
 * saw a change, the repository had no `tse_mode` column to write, and the caller was told the
 * fiscal mode had been switched when nothing was written.
 *
 * These tests pin the removal, and pin that shop-info updates leave the real owner alone. Adding
 * the column back instead would give a safety-critical fiscal setting two competing sources of
 * truth, only one of which `TseServiceFactory` actually dispatches on.
 */
@Tag("testdb")
@DisplayName("ShopInfo — TSE mode is owned by TSE_CONFIG, not shop-info")
class ShopInfoTseModeOwnershipTest {
    private lateinit var db: TestDbScope
    private lateinit var repository: ShopInfoRepository
    private lateinit var configRepository: ConfigurationRepository

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        repository = db.seed.repository()
        configRepository = ConfigurationRepositoryImpl(db.engine, emptyList())
    }

    @AfterEach
    fun teardown() = db.close()

    /** [block] in one write transaction of the test's engine, where the old test used an Exposed `transaction`. */
    private fun <T> transaction(block: () -> T): T = db.seed.write(block)

    private fun createRequest() =
        ShopInfoDto.CreateShopInfoRequestDto(
            shopName = "Cafe",
            shopAddress = "Main 1",
            shopCity = "Berlin",
            zipCode = 10115,
            shopCountry = "Germany",
            shopPhone = "030-1",
            shopTimezone = "Europe/Berlin",
        )

    @Test
    fun everyUpdateFieldHasSomewhereToBeWritten() {
        // The general invariant the tseMode bug violated: a field is only meaningful on the update
        // DTO if the shop row stores it, i.e. `ShopInfoRepositoryImpl.update` writes it and the
        // [ShopInfoRecord] it returns reads it back. Anything declared here but absent from the record
        // is silently dropped while still counting towards hasChanges() — i.e. a phantom 200. Driven
        // off the serial descriptor because that, not the Kotlin class, is the wire contract clients
        // actually send.
        val recordFields =
            ShopInfoRecord::class.java.declaredFields
                .map { it.name }
                .toSet()

        val orphaned =
            ShopInfoDto.UpdateShopInfoRequestDto
                .serializer()
                .descriptor
                .elementNames
                .filterNot { it in recordFields }

        assertTrue(
            orphaned.isEmpty(),
            "UpdateShopInfoRequestDto declares field(s) with no ShopInfoRecord property: " +
                "$orphaned. Either wire them up in ShopInfoRepositoryImpl.update, or drop them " +
                "from the DTO and hasChanges() — do not leave them silently unwritten.",
        )
    }

    @Test
    fun tseModeIsNotPartOfTheShopInfoUpdateContract() {
        val fields =
            ShopInfoDto.UpdateShopInfoRequestDto
                .serializer()
                .descriptor.elementNames
        assertFalse(
            "tseMode" in fields,
            "TSE mode belongs to ConfigKey.TSE_CONFIG. Re-exposing it on shop-info creates a " +
                "second source of truth for a fiscal setting.",
        )
    }

    @Test
    fun aTseModeOnlyBodyIsNotAChange() {
        // The concrete regression. ContentNegotiation runs with ignoreUnknownKeys = true, so a
        // stale client may still send this shape; it must now fall into the "no changes" branch
        // rather than being reported as a successful TSE mode switch.
        val json = Json { ignoreUnknownKeys = true }

        val request =
            json.decodeFromString<ShopInfoDto.UpdateShopInfoRequestDto>(
                """{"tseMode":"NORMAL"}""",
            )

        assertFalse(
            request.hasChanges(),
            "a body that only carries tseMode changes nothing in shop_info and must not be " +
                "reported as a change",
        )
    }

    @Test
    fun shopInfoUpdateLeavesTheRealTseModeUntouched() =
        runBlocking {
            // Ownership, stated positively: TSE mode lives in the shop_configuration key-value store,
            // and writing shop-info neither reads nor disturbs it.
            val shop = transaction { repository.create(createRequest()) }
            val shopId = shop.shopId

            val storedConfig =
                TseConfigDto.TseConfig(
                    mode = TseMode.NORMAL,
                    timeAdminPin = "12345",
                )
            transaction {
                runBlocking {
                    configRepository.setSetting(
                        shopId = shopId,
                        configKey = ConfigKey.TSE_CONFIG,
                        value = Json.encodeToString(TseConfigDto.TseConfig.serializer(), storedConfig),
                    )
                }
            }

            transaction {
                repository.update(shopId, ShopInfoDto.UpdateShopInfoRequestDto(shopCity = "Hamburg"))
            }

            val modeAfter =
                transaction {
                    runBlocking { configRepository.getSetting(shopId, ConfigKey.TSE_CONFIG.key) }
                }?.jsonObject?.get("mode")?.jsonPrimitive?.content

            assertEquals(TseMode.NORMAL.name, modeAfter, "shop-info update must not touch TSE_CONFIG")
            assertEquals("Hamburg", transaction { repository.findById(shopId) }?.shopCity)
        }
}
