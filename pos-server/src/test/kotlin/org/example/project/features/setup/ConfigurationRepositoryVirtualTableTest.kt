package org.example.project.features.setup

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.data.repository.ConfigurationRepositoryImpl
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Pins which virtual table [ConfigurationRepository.initializeDefaults] provisions.
 *
 * Until the quick-sale removal (314bf97f9) setup created a QUICK_SALE virtual table, while the
 * VOUCHER table was only created as a side effect of saving voucher settings through `setSetting`
 * — never during `initializeDefaults`, which seeds VOUCHER_CONFIG by inserting straight into
 * ShopConfigurationTable. That left a fresh install with an unusable QUICK_SALE table and no
 * VOUCHER table, so the counter voucher sale
 * (`VoucherServiceImpl.createCounterVoucher`, which opens its session on the VOUCHER table)
 * failed until someone re-saved voucher settings.
 *
 * The QUICK_SALE *location type* is deliberately still seeded, so historical quick-sale bills stay
 * resolvable; what must not come back is a QUICK_SALE *RTable* nothing can open a session on. On TestDb.
 */
@Tag("testdb")
@DisplayName("initializeDefaults provisions the VOUCHER virtual table, not QUICK_SALE")
class ConfigurationRepositoryVirtualTableTest {
    private lateinit var db: TestDbScope

    /** The server's configuration repository, with its voucher contributor (as `reposModuleOn` wires it). */
    private lateinit var repository: ConfigurationRepository

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        repository = db.seed.repository()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    /** [block] in one write transaction of the test's engine, where the old test used `dbQuery`. */
    private suspend fun <T> inWriteTx(block: () -> T): T = db.engine.transactor.run(write = true, block = block)

    /** The table number of the first table of [locationTypeId], or null when there is none. */
    private fun tableFor(locationTypeId: Long): String? =
        db.sql.strings("SELECT table_number FROM r_table WHERE location_type_id = ? ORDER BY table_id", locationTypeId).firstOrNull()

    private fun categoryNamed(name: String): Long? = db.sql.longs("SELECT id FROM product_category WHERE \"name\" = ?", name).firstOrNull()

    private fun paymentTypeNamed(name: String): Map<String, Any?>? =
        db.sql.rows("SELECT id, is_voucher FROM payment_type WHERE \"name\" = ?", name).firstOrNull()

    @Test
    fun `initializeDefaults creates the VOUCHER virtual table the counter sale needs`() {
        val shopId = db.seed.shop().shopId
        assertNull(tableFor(WellKnownLocationTypes.VOUCHER), "precondition: no VOUCHER table yet")

        runBlocking { inWriteTx { repository.initializeDefaults(shopId) } }

        val voucherTable =
            assertNotNull(
                tableFor(WellKnownLocationTypes.VOUCHER),
                "initializeDefaults must provision the VOUCHER table",
            )
        assertEquals("VOUCHER", voucherTable)
    }

    @Test
    fun `initializeDefaults no longer creates a QUICK_SALE table`() {
        val shopId = db.seed.shop().shopId

        runBlocking { inWriteTx { repository.initializeDefaults(shopId) } }

        assertNull(
            tableFor(WellKnownLocationTypes.QUICK_SALE),
            "the quick-sale flow was removed; nothing can open a session on such a table",
        )
    }

    @Test
    fun `initializeDefaults is idempotent and does not duplicate the VOUCHER table`() {
        val shopId = db.seed.shop().shopId

        runBlocking {
            inWriteTx { repository.initializeDefaults(shopId) }
            inWriteTx { repository.initializeDefaults(shopId) }
        }

        val count = db.sql.long("SELECT COUNT(*) FROM r_table WHERE location_type_id = ?", WellKnownLocationTypes.VOUCHER)
        assertEquals(1L, count, "repeated setup must not stack up VOUCHER tables")
    }

    @Test
    fun `test_configuration_repository_without_contributors_has_no_voucher_side_effects`() {
        val shopId = db.seed.shop().shopId

        runBlocking {
            inWriteTx {
                ConfigurationRepositoryImpl(db.engine, emptyList()).initializeDefaults(shopId)
                ConfigurationRepositoryImpl(db.engine, emptyList()).setSetting(shopId, ConfigKey.VOUCHER_CONFIG, VOUCHER_ON)
            }
        }

        assertNull(tableFor(WellKnownLocationTypes.VOUCHER))
        assertNull(categoryNamed("VOUCHER"))
        assertNull(paymentTypeNamed("GUTSCHEIN"))
    }

    @Test
    fun `test_voucher_provisioning_runs_on_setting_write_and_defaults`() {
        val shopId = db.seed.shop().shopId

        runBlocking { inWriteTx { repository.initializeDefaults(shopId) } }
        assertNotNull(tableFor(WellKnownLocationTypes.VOUCHER))

        runBlocking { inWriteTx { repository.setSetting(shopId, ConfigKey.VOUCHER_CONFIG, VOUCHER_ON) } }

        assertNotNull(categoryNamed("VOUCHER"))
        assertNotNull(
            db.sql.longs("SELECT id FROM product WHERE product_type = ? AND product_number = ?", ProductType.VOUCHER, "VOU").firstOrNull(),
        )
        val payment = paymentTypeNamed("GUTSCHEIN")
        assertNotNull(payment)
        assertEquals(true, payment["is_voucher"])
    }

    private companion object {
        const val VOUCHER_ON =
            """{"enabled":true,"sources":[{"type":"INTERNAL","name":"Internal System Vouchers","enabled":true,"description":"POS vouchers"}]}"""
    }
}
