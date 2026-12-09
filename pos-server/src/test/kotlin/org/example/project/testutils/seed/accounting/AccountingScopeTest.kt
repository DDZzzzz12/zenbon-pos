package org.example.project.testutils.seed.accounting

import org.example.project.features.supplier.data.service.InvoiceSupplierAssignment
import org.example.project.features.supplier.data.service.SupplierResolver
import org.example.project.features.supplier.domain.models.SupplierRecord
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.testApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach

/**
 * A test class on its own `TestDb` database per test (step 5 S4i), for accounting tests that build repositories or
 * services by hand instead of starting the app: [db] is opened (boot defaults seeded) before each test and closed after
 * it; with [withShop] a shop is created first and its id kept in [shopId], as the old `testApp(setupData =
 * { TestData.createShopInfo() })` did. [tx] is the old `transaction {}`: one write transaction of the engine's
 * transactor, in which repositories from [repository] run on the transaction's connection. Never call [seed] helpers inside
 * [tx]: each of them is its own transaction on another connection.
 */
abstract class AccountingScopeTest(
    private val withShop: Boolean = true,
) {
    protected lateinit var db: TestDbScope

    protected val seed: TestSeed get() = db.seed

    protected var shopId: Long = 0L

    /** [shopId] under a name no row's own `shopId` shadows inside an insert block. */
    protected val seededShopId: Long get() = shopId

    /** Row access to the accounting tables ([AccountingTables]), usable inside and outside [tx]. */
    protected val fx: AccountingTables by lazy { AccountingTables(db.engine) }

    /** The allocation fixtures ([AllocationRows]), usable inside and outside [tx]. */
    protected val alloc: AllocationRows by lazy { AllocationRows(db.seed) }

    @BeforeEach
    fun openScope() {
        db = TestDbScope.open()
        if (withShop) shopId = db.seed.shop().shopId
    }

    @AfterEach
    fun closeScope() {
        db.close()
    }

    protected fun <T> tx(block: () -> T): T = db.seed.write(block)

    /**
     * [block] inside the app running on this test's database (`testApp(engine = …)`), for a test whose service reads
     * the process-wide `ShopConfigurationManager`, which only the app's Koin wires to this engine.
     */
    protected fun withApp(block: suspend () -> Unit) = testApp(engine = { db.engine }) { _ -> block() }

    /** The creditor [invoice] is linked to now, re-read (`testutils.linkedSupplier`'s twin). */
    protected fun linkedSupplier(invoice: DbInvoice): DbSupplier? =
        fx.invoices
            .findById(invoice.id)
            ?.supplierId
            ?.let { fx.suppliers.findById(it) }

    /** The supplier row of [record] (`testutils.supplierEntity`'s twin). */
    protected fun supplierEntity(record: SupplierRecord): DbSupplier = checkNotNull(fx.suppliers.findById(record.id))

    /** The production invoice-supplier assignment on this database (`testutils.testSupplierAssignment`'s twin). */
    protected fun testSupplierAssignment(suppliers: SupplierRepository = repository()): InvoiceSupplierAssignment =
        InvoiceSupplierAssignment(SupplierResolver(suppliers, repository()), repository())

    protected inline fun <reified T : Any> repository(): T = db.seed.repository()
}
