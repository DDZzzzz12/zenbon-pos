package org.example.project.testutils.seed

import kotlinx.coroutines.runBlocking
import org.example.project.catalog.ProductCategoryDraft
import org.example.project.catalog.ProductCategoryRecord
import org.example.project.catalog.ProductCategoryRepository
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.dto.employee.EmployeeDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.kassenbuch.data.service.KassenbuchEntryWriter
import org.example.project.features.kassenbuch.domain.KassenbuchEntryDrafts
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.NewCashBook
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.order.domain.models.NewOrderItem
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.payment.domain.models.PaymentTypeRecord
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.product.domain.models.ProductChange
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.promotion.data.repository.PromotionRepositoryImpl
import org.example.project.features.promotion.domain.models.PromotionChange
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.features.table.domain.models.RTableRecord
import org.example.project.features.table.domain.models.RTableValues
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.money.Decimal
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.hashPassword
import org.koin.core.Koin
import org.koin.dsl.koinApplication
import java.util.UUID

/**
 * Test fixtures through the production repositories (decision D4), for a test on any engine — the host `TestDb` today.
 * The repositories come from an isolated Koin built from `reposModuleOn { engine }` (no global Koin needed or touched),
 * so they are wired exactly as production wires them; every call is one write transaction of the engine's transactor,
 * on the shop clock (`currentTimeStamp`, which a test may pin with `registerTimeProvider`). Use [rows] for what no
 * repository can write and [TestSql] to read.
 *
 * The defaults are `TestData`'s, value for value (shop "Test Shop" with tax number `12345/67890`, password
 * [DEFAULT_PASSWORD], VAT `A` 19 % / `B` 7 %, category sort position 1, products of type FOOD, tables with four seats
 * indoors), so a test moved off `TestData` keeps the data it was written against. A test that needs the boot data
 * (location types, permission groups, the terminal-device employee) seeds [BootDefaults] first: an employee is put in
 * its role's permission group, which must exist.
 *
 * Where a helper goes through a repository rather than the old fixture's column write, the row can carry what the
 * repository also stamps (`setTableStatus` re-stamps the table's sync column; `setting` runs the configuration
 * contributors, as the setting route does).
 *
 * Building the isolated Koin resolves the engine binding, which installs it into `AuditBridge` as production does.
 * [close] closes that Koin (not the engine, which the test's handle owns).
 */
class TestSeed(
    private val engine: DatabaseEngine,
) : AutoCloseable {
    private val koinApp = lazy { koinApplication { modules(serializationModule, reposModuleOn { engine }) } }
    private val koin: Koin by lazy { koinApp.value.koin }

    override fun close() {
        if (koinApp.isInitialized()) koinApp.value.close()
    }

    /** Bound in `ServicesModule`, not `reposModuleOn`, so built here as production builds it. */
    private val promotions by lazy { PromotionRepositoryImpl(engine, ::currentTimeStamp) }

    /** The row builder over the same engine. */
    val rows: TestRowWriter by lazy { TestRowWriter(engine) }

    /** A shop (`ShopInfoRepository.create`), with `TestData.createShopInfo`'s defaults. */
    fun shop(
        shopName: String = "Test Shop",
        companyName: String? = "Test Company",
        shopAddress: String = "123 Test Street",
        shopCity: String = "Test City",
        zipCode: Int = 12345,
        shopCountry: String = "DE",
        shopPhone: String = "+49 123 456789",
        shopTaxNumber: String? = "12345/67890",
        ustIdNr: String? = null,
    ): ShopInfoRecord =
        write {
            repo<ShopInfoRepository>().create(
                ShopInfoDto.CreateShopInfoRequestDto(
                    shopName = shopName,
                    companyName = companyName,
                    shopAddress = shopAddress,
                    shopCity = shopCity,
                    zipCode = zipCode,
                    shopCountry = shopCountry,
                    shopPhone = shopPhone,
                    shopTaxNumber = shopTaxNumber,
                    ustIdNr = ustIdNr,
                    shopTimezone = "Europe/Berlin",
                ),
            )
        }

    /** Deletes every shop but [keep] (fixtures that create a second shop where only one is read). */
    fun deleteShopsExcept(keep: Long) =
        write {
            val shops = repo<ShopInfoRepository>()
            shops.findAll().filter { it.shopId != keep }.forEach { shops.delete(it.shopId) }
        }

    /** An active employee of [role] in that role's permission group, password [password] (hashed as login checks it). */
    fun employee(
        role: EmployeeRole,
        employeeNumber: String,
        username: String,
        password: String = DEFAULT_PASSWORD,
        trainingMode: Boolean = false,
    ): EmployeeRecord {
        val hashed = runBlocking { hashPassword(password) }
        return write {
            repo<EmployeeRepository>().createEmployee(
                EmployeeDto.CreateEmployeeRequestDto(username = username, password = hashed, role = role.name, trainingMode = trainingMode),
                employeeNumber,
            )
        }
    }

    fun admin(
        employeeNumber: String = "ADM001",
        username: String = "admin",
    ): EmployeeRecord = employee(EmployeeRole.ADMIN, employeeNumber, username)

    fun manager(
        employeeNumber: String = "MGR001",
        username: String = "manager",
        trainingMode: Boolean = false,
    ): EmployeeRecord = employee(EmployeeRole.MANAGER, employeeNumber, username, trainingMode = trainingMode)

    fun cashier(
        employeeNumber: String = "CSH001",
        username: String = "cashier",
    ): EmployeeRecord = employee(EmployeeRole.CASHIER, employeeNumber, username)

    fun employeeByUsername(username: String): EmployeeRecord =
        read { repo<EmployeeRepository>().getEmployeeByUsername(username) } ?: error("no employee '$username'")

    /** VAT [vatId] at [rate] (a fraction: `0.1900`), created when missing; returns its id. */
    fun vat(
        vatId: String,
        vatClass: String,
        rate: String,
    ): String =
        write {
            val vats = repo<VatRepository>()
            (vats.findById(vatId) ?: vats.create(vatId, vatClass, Decimal.parse(rate))).id
        }

    /** `TestData.createDefaultVatRates`: `A` Normal 19 % and `B` Reduced 7 %, fetched or created; their ids. */
    fun defaultVatRates(): List<String> = listOf(vat("A", "Normal", "0.1900"), vat("B", "Reduced", "0.0700"))

    fun paymentType(
        name: String,
        isCash: Boolean = true,
        isVoucher: Boolean = false,
    ): PaymentTypeRecord = write { repo<PaymentTypeRepository>().createPaymentType(name, isCash = isCash, isActive = true, isVoucher = isVoucher) }

    fun paymentTypeByName(name: String): PaymentTypeRecord = read { repo<PaymentTypeRepository>().findByName(name) } ?: error("no payment type '$name'")

    fun category(name: String = "Test Category"): ProductCategoryRecord =
        write { repo<ProductCategoryRepository>().create(ProductCategoryDraft(null, name, null, null, null, true, Decimal.parse("1.00000"), "EVERYWHERE")) }

    fun product(
        categoryId: Int,
        name: String = "Test Product",
        productNumber: String = "PRD001",
        price: String = "9.9900",
        productType: ProductType = ProductType.FOOD,
    ): ProductRecord =
        write {
            repo<ProductRepository>().create(
                ProductChange(
                    productNumber = productNumber,
                    name = name,
                    enName = null,
                    chName = null,
                    description = null,
                    price = Decimal.parse(price),
                    categoryId = categoryId,
                    productType = productType,
                    isActive = true,
                    allowCustomPrice = false,
                    imageUrl = null,
                    pfandTypeId = null,
                ),
            )
        }

    fun productByNumber(productNumber: String): ProductRecord =
        read { repo<ProductRepository>().findByNumber(productNumber) } ?: error("no product '$productNumber'")

    /** A FREE table (`RTableRepository.create`). */
    fun table(
        tableNumber: String,
        seats: Int? = 4,
        locationTypeId: Long = WellKnownLocationTypes.INDOOR,
    ): RTableRecord = write { repo<RTableRepository>().create(tableValues(tableNumber, seats, locationTypeId, TableStatus.FREE)) }

    fun tableByNumber(tableNumber: String): RTableRecord = read { repo<RTableRepository>().findByNumber(tableNumber) } ?: error("no table '$tableNumber'")

    /** Writes [status] on table [table] (`RTableRepository.update`, which stamps the row). */
    fun setTableStatus(
        table: RTableRecord,
        status: TableStatus,
    ) = write { repo<RTableRepository>().update(table.id, tableValues(table.tableNumber, table.seats, table.locationTypeId, status)) }

    /**
     * `TestData.createTableWithSession`: a cashier `tbl_<number>` (as the old fixture made), a table, and an open session
     * on it owned by [owner] (the cashier when null) with [training]; the table OCCUPIED by it.
     */
    fun tableWithSession(
        tableNumber: String,
        owner: UUID? = null,
        training: Boolean = false,
    ): SeededSession {
        val cashier = cashier(employeeNumber = "TBL_$tableNumber", username = "tbl_$tableNumber")
        val table = table(tableNumber)
        val sessionId =
            write {
                val id = repo<TableSessionRepository>().open(table.id, owner ?: cashier.id, training)
                check(repo<RTableRepository>().occupy(table.id, id)) { "table ${table.id} vanished" }
                id
            }
        return SeededSession(table.id, sessionId)
    }

    /** Completes [session] now and frees its table, as a till does once the last line is paid. */
    fun completeAndFree(session: SeededSession) =
        write {
            repo<TableSessionRepository>().complete(session.sessionId, null)
            repo<RTableRepository>().reset(session.tableId)
        }

    /** Completes session [sessionId] now and leaves its table as it is (a stale OCCUPIED table). */
    fun completeSession(sessionId: Long) = write { repo<TableSessionRepository>().complete(sessionId, null) }

    /** One line in session [sessionId] at [price] (unit and final), no discount, then set to [status]; its id. */
    fun orderItem(
        sessionId: Long,
        productId: Long,
        price: String,
        vatId: String,
        status: ItemStatus = ItemStatus.OPEN,
    ): Long =
        write {
            val items = repo<OrderItemRepository>()
            val id =
                items.insert(
                    NewOrderItem(
                        orderId = null,
                        sessionId = sessionId,
                        productId = productId,
                        unitPrice = Decimal.parse(price),
                        finalPrice = Decimal.parse(price),
                        vatId = vatId,
                        discount = Decimal.ONE,
                        customPrice = false,
                        takeAway = false,
                        sideNotes = null,
                    ),
                )
            if (status != ItemStatus.OPEN) items.setStatus(listOf(id), status)
            id
        }

    /** An active, single-use, combinable percentage promotion valid from now; its id. */
    fun percentagePromotion(
        name: String,
        percent: String,
        scope: PromotionScope,
        targetProductId: Long?,
        createdBy: UUID,
    ): Long =
        write {
            promotions
                .create(
                    PromotionChange(
                        name = name,
                        description = null,
                        discountType = DiscountType.PERCENTAGE,
                        discountValue = Decimal.parse(percent),
                        scope = scope,
                        targetProductId = targetProductId,
                        isMultiUse = false,
                        combinable = true,
                        validFrom = currentTimeStamp(),
                        validUntil = null,
                        isActive = true,
                    ),
                    createdBy,
                ).id
        }

    /** A cash book of [shopId] (`CashBookRecordRepository.create`): no cost centres, MANUAL. */
    fun cashBook(
        shopId: Long,
        name: String,
        isFiscal: Boolean,
        datevAccount: String,
    ): CashBookRecord =
        write {
            repo<CashBookRecordRepository>().create(
                NewCashBook(shopId, name, isFiscal, datevAccount, kost1 = null, kost2 = null, closeInterval = CashBookCloseInterval.MANUAL),
            )
        }

    /** The shop's fiscal Ladenkasse, created when it has none (`CashBookRecordRepository.fiscalBookFor`). */
    fun fiscalBook(shopId: Long): CashBookRecord = write { repo<CashBookRecordRepository>().fiscalBookFor(shopId) }

    /**
     * `TestData.fundCashBook`: one plain CASH_DEPOSIT of [amount] into book [cashBookId] (null = the shop's fiscal book),
     * booked by [employeeId], written PENDING through the production `KassenbuchEntryWriter` — no document, terminal or
     * signature, so a test's signing payloads, audit rows and Eigenbelege stay untouched.
     */
    fun fundCashBook(
        shopId: Long,
        employeeId: UUID,
        amount: String,
        cashBookId: Long? = null,
    ) = write {
        val writer = repo<KassenbuchEntryWriter>()
        val book = cashBookId ?: repo<CashBookRecordRepository>().fiscalBookFor(shopId).id

        @Suppress("DEPRECATION")
        val today = currentTimeStamp().date.let { "%02d.%02d.%04d".format(it.dayOfMonth, it.monthNumber, it.year) }
        val header =
            KassenbuchDto.KassenbuchData(
                entryType = KassenbuchEntryType.CASH_DEPOSIT,
                belegNr = writer.nextBelegNr(book),
                vorzBetrag = amount,
                belegDatum = today,
                belegtext = "Einlage (Testfixture)",
                cashBookId = cashBookId,
            )
        val lines = listOf(KassenbuchDto.LineItemData(vorzBetrag = amount, ustSatz = null))
        writer.create(KassenbuchEntryDrafts.of(shopId, employeeId, header, lines, TseSigningStatus.PENDING)).id
    }

    /** Stores setting [key] of shop [shopId] (`ConfigurationRepository.setSetting`, its contributors included). */
    fun setting(
        shopId: Long,
        key: ConfigKey,
        value: Any,
        description: String? = null,
    ) = write { repo<ConfigurationRepository>().setSetting(shopId, key, value, description) }

    fun deleteSetting(
        shopId: Long,
        key: ConfigKey,
    ) = write { repo<ConfigurationRepository>().deleteSetting(shopId, key.key) }

    /** A `documents` row as an upload leaves it (`DocumentRecordRepository.create`); its id. */
    fun document(document: NewDocument): Long = write { repo<DocumentRecordRepository>().create(document).id }

    /** A repository (or other binding of `reposModuleOn`) on this engine, for a call this class has no helper for. */
    inline fun <reified T : Any> repository(): T = koinForInline().get()

    /** Runs [block] in one write transaction of the engine (repository calls through [repository] join it). */
    fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    fun <T> read(block: () -> T): T = runBlocking { engine.transactor.run(block = block) }

    @PublishedApi
    internal fun koinForInline(): Koin = koin

    private inline fun <reified T : Any> repo(): T = koin.get()

    private fun tableValues(
        tableNumber: String,
        seats: Int?,
        locationTypeId: Long,
        status: TableStatus,
    ) = RTableValues(tableNumber, seats, locationTypeId, status, null, null, null, null, null, assignmentPriority = 0)

    companion object {
        const val DEFAULT_PASSWORD = "test1234"
    }
}
