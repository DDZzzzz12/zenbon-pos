package org.example.project.features.voucher

import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What [VoucherProvisioning] leaves in the category, product and payment-type tables as the voucher config is toggled.
 * On TestDb: the setting goes through the production `ConfigurationRepository` with its voucher contributor
 * (`TestSeed.setting`), the rows are read with `TestSql`.
 */
@Tag("testdb")
@DisplayName("VoucherProvisioning writes the VOUCHER category, VOU product and GUTSCHEIN payment type")
class VoucherProvisioningTest {
    private lateinit var db: TestDbScope
    private var shopId = 0L

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        shopId = db.seed.shop().shopId
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    private fun setVoucherConfig(enabled: Boolean) {
        val config =
            """{"enabled":$enabled,"sources":[{"type":"INTERNAL","name":"Internal System Vouchers",""" +
                """"enabled":$enabled,"description":"POS vouchers"}]}"""
        db.seed.setting(shopId, ConfigKey.VOUCHER_CONFIG, config)
    }

    private data class Category(
        val id: Int,
        val active: Boolean,
        val sort: BigDecimal,
    )

    private data class Product(
        val id: Long,
        val active: Boolean,
        val price: BigDecimal,
        val code: String?,
        val categoryId: Int,
        val type: ProductType,
    )

    private data class Payment(
        val id: Long,
        val active: Boolean,
        val voucher: Boolean,
        val cash: Boolean,
    )

    private fun categories() =
        db.sql.rows("SELECT id, is_active, sort_position FROM product_category WHERE name = 'VOUCHER' ORDER BY id").map {
            Category(it.long("id").toInt(), it.bool("is_active"), it.decimal("sort_position"))
        }

    private fun products() =
        db.sql.rows("SELECT id, is_active, price, product_code, category_id, product_type FROM product WHERE product_number = 'VOU' ORDER BY id").map {
            Product(
                it.long("id"),
                it.bool("is_active"),
                it.decimal("price"),
                it["product_code"] as String?,
                it.long("category_id").toInt(),
                ProductType.valueOf(it["product_type"] as String),
            )
        }

    private fun payments() =
        db.sql.rows("SELECT id, is_active, is_voucher, is_cash FROM payment_type WHERE name = 'GUTSCHEIN' ORDER BY id").map {
            Payment(it.long("id"), it.bool("is_active"), it.bool("is_voucher"), it.bool("is_cash"))
        }

    private data class VoucherTable(
        val id: Long,
        val number: String,
        val seats: Int?,
        val status: TableStatus,
        val active: Boolean,
        val system: Boolean,
        val priority: Int,
        val sessionId: Long?,
    )

    private fun voucherTables() =
        db.sql
            .rows(
                "SELECT table_id, table_number, seats, table_status, is_active, is_system, assignment_priority, current_table_session_id " +
                    "FROM r_table WHERE location_type_id = ? ORDER BY table_id",
                WellKnownLocationTypes.VOUCHER,
            ).map {
                VoucherTable(
                    it.long("table_id"),
                    it["table_number"] as String,
                    it.longOrNull("seats")?.toInt(),
                    TableStatus.valueOf(it["table_status"] as String),
                    it.bool("is_active"),
                    it.bool("is_system"),
                    it.long("assignment_priority").toInt(),
                    it.longOrNull("current_table_session_id"),
                )
            }

    @Test
    fun `provisioning writes the change-feed rows a till syncs from, for payment type, product and category`() {
        setVoucherConfig(enabled = true)
        val rows = db.sql.rows("SELECT type, operation, entity_name FROM entry_log WHERE entity_name IN ('GUTSCHEIN','VOU','VOUCHER')")

        fun has(
            type: String,
            op: String,
            name: String,
        ) = rows.any { it["type"] == type && it["operation"] == op && it["entity_name"] == name }
        assertTrue(has("PAYMENT_TYPE", "CREATE", "GUTSCHEIN"), rows.toString())
        assertTrue(has("PRODUCT", "CREATE", "VOU"), rows.toString())
        assertTrue(has("CATEGORY", "CREATE", "VOUCHER"), rows.toString())

        setVoucherConfig(enabled = false)
        val after = db.sql.rows("SELECT type, operation, entity_name FROM entry_log WHERE entity_name = 'GUTSCHEIN' AND operation = 'UPDATE'")
        assertTrue(after.isNotEmpty(), "disabling must record the payment type's deactivation")
    }

    @Test
    fun `the VOUCHER table is created once as a system table and an existing non-system one is marked`() {
        setVoucherConfig(enabled = true)
        setVoucherConfig(enabled = true)

        val created = voucherTables().single()
        assertEquals(VoucherTable(created.id, "VOUCHER", null, TableStatus.FREE, true, true, 0, null), created)

        db.seed.write { db.seed.repository<RTableRepository>().deleteAll() }
        val legacyId = db.seed.table("GS", seats = null, locationTypeId = WellKnownLocationTypes.VOUCHER).id

        setVoucherConfig(enabled = true)

        val marked = voucherTables().single()
        assertEquals(legacyId, marked.id, "the existing table is adopted, not duplicated")
        assertEquals("GS", marked.number)
        assertTrue(marked.system)
    }

    @Test
    fun `enabling creates exactly one category, product and payment type`() {
        setVoucherConfig(enabled = true)

        val category = categories().single()
        assertTrue(category.active)
        assertEquals(0, BigDecimal("999.99").compareTo(category.sort))
        assertEquals("999.99000", category.sort.toPlainString())

        val product = products().single()
        assertTrue(product.active)
        assertEquals(ProductType.VOUCHER, product.type)
        assertEquals("0.0000", product.price.toPlainString())
        assertEquals(category.id, product.categoryId)
        assertNull(product.code, "a voucher has no barcode: product_code is NULL")

        val payment = payments().single()
        assertTrue(payment.active)
        assertTrue(payment.voucher)
        assertFalse(payment.cash)
    }

    @Test
    fun `enabling twice changes nothing`() {
        setVoucherConfig(enabled = true)
        val before = Triple(categories(), products(), payments())

        setVoucherConfig(enabled = true)

        assertEquals(before, Triple(categories(), products(), payments()))
    }

    @Test
    fun `disabling deactivates all three and re-enabling reactivates the same rows`() {
        setVoucherConfig(enabled = true)
        val created = Triple(categories().single(), products().single(), payments().single())

        setVoucherConfig(enabled = false)
        assertFalse(categories().single().active)
        assertFalse(products().single().active)
        assertFalse(payments().single().active)
        assertTrue(payments().single().voucher, "disabling keeps the voucher flag")

        setVoucherConfig(enabled = true)
        assertEquals(created, Triple(categories().single(), products().single(), payments().single()))
    }

    @Test
    fun `disabling before anything was provisioned creates nothing`() {
        setVoucherConfig(enabled = false)

        assertTrue(categories().isEmpty())
        assertTrue(products().isEmpty())
        assertTrue(payments().isEmpty())
    }

    @Test
    fun `a payment type named GUTSCHEIN without the voucher flag is adopted, not duplicated`() {
        // As `TestData.createPaymentType(name = "GUTSCHEIN", isActive = false)` left it: a cash tender, inactive.
        db.seed.write { db.seed.repository<PaymentTypeRepository>().createPaymentType("GUTSCHEIN", isCash = true, isActive = false) }

        setVoucherConfig(enabled = true)

        val payment = payments().single()
        assertTrue(payment.active)
        assertTrue(payment.voucher)
    }
}
