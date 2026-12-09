package org.example.project.testutils

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import org.example.project.database.DatabaseFactory
import org.example.project.db.Transactor
import org.example.project.export.dsfinvk.model.TseTarFile
import org.example.project.features.bill.data.repository.BillPromotionRepositoryImpl
import org.example.project.features.bill.data.repository.BillRepositoryImpl
import org.example.project.features.bill.data.repository.BillVatDetailRepositoryImpl
import org.example.project.features.bill.domain.service.BillInvoiceLink
import org.example.project.features.dsfinvk.data.service.DsfinvkExportServiceImpl
import org.example.project.features.dsfinvk.data.service.DsfinvkPackageRows
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriod
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodReader
import org.example.project.features.dsfinvk.data.service.DsfinvkSources
import org.example.project.features.dsfinvk.data.service.TseTarAssembly
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.order.data.repository.CancellationRepositoryImpl
import org.example.project.features.order.data.repository.OrderItemRepositoryImpl
import org.example.project.features.order.data.repository.OrderRepositoryImpl
import org.example.project.features.payment.data.repository.PaymentRepositoryImpl
import org.example.project.features.salesinvoice.data.service.SalesInvoiceBillInvoiceLink
import org.example.project.features.tse.data.repository.TseExportArchiveRepositoryImpl
import org.example.project.features.tse.data.repository.TseLateSigningRepositoryImpl
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.repository.TseExportArchiveRepository
import org.example.project.features.zBon.data.repository.ZBonRecordRepositoryImpl
import org.example.project.features.zBon.data.repository.ZBonSummaryRepositoryImpl
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.utils.formatter.currentTimeStamp

/**
 * The DSFinV-K export's sources on the engine, for the tests that construct the export by hand: the production record
 * repositories over the booted engine, as Koin wires them, with [invoices] as the clearing-original port and
 * [archives] as the TSE archive register (the engine's when null).
 */
fun testDsfinvkSources(
    invoices: BillInvoiceLink = SalesInvoiceBillInvoiceLink(),
    archives: TseExportArchiveRepository? = null,
): DsfinvkSources {
    val engine = DatabaseFactory.engine()
    val tse = TseTransactionRepositoryImpl(engine)
    return DsfinvkSources(
        zBons = ZBonRecordRepositoryImpl(engine),
        summaries = ZBonSummaryRepositoryImpl(engine),
        shops = testShopInfoRepository(),
        config = testConfigurationRepository(),
        bills = BillRepositoryImpl(engine),
        vatDetails = BillVatDetailRepositoryImpl(engine),
        payments = PaymentRepositoryImpl(engine),
        paymentTypes = testPaymentTypeRepository(),
        billPromotions = BillPromotionRepositoryImpl(engine),
        promotions = testPromotionRepository(),
        orders = OrderRepositoryImpl(engine),
        orderItems = OrderItemRepositoryImpl(engine),
        cancellations = CancellationRepositoryImpl(engine),
        vouchers = testVoucherRepository(),
        redeems = testVoucherRedeemRepository(),
        sessions = testTableSessionRepository(),
        tables = testRTableRepository(),
        customers = testCustomerRepository(),
        products = testProductRepository(),
        productExtras = testProductExtrasRepository(),
        vats = testVatRepository(),
        employees = testEmployeeRepository(),
        terminals = testTerminalRepository(),
        kassenbuch = KassenbuchRecordRepositoryImpl(engine),
        books = CashBookRecordRepositoryImpl(engine, ::currentTimeStamp),
        tse = tse,
        tseTransactions = tse,
        lateSigning = TseLateSigningRepositoryImpl(engine),
        archives = archives ?: TseExportArchiveRepositoryImpl(engine),
        invoices = invoices,
    )
}

/**
 * The DSFinV-K export over [testDsfinvkSources] and the engine's transactor, as Koin wires it; [packager] replaces the
 * ZIP build ([DsfinvkPackageRows.zip]) for a test that observes it.
 */
fun testDsfinvkExportService(
    tseAdminProvider: TseAdminProvider? = null,
    invoices: BillInvoiceLink = SalesInvoiceBillInvoiceLink(),
    json: Json = testJson,
    tx: Transactor = testTransactor(),
    archives: TseExportArchiveRepository? = null,
    tseTarAssembly: TseTarAssembly = TseTarAssembly(),
    packager: (DsfinvkPackageRows, List<TseTarFile>) -> ByteArray = DsfinvkPackageRows::zip,
): DsfinvkExportServiceImpl =
    DsfinvkExportServiceImpl.withPackager(
        json = json,
        sources = testDsfinvkSources(invoices, archives),
        tx = tx,
        tseAdminProvider = tseAdminProvider,
        tseTarAssembly = tseTarAssembly,
        packager = packager,
    )

/** The export's period reader over [testDsfinvkSources]. */
fun testDsfinvkPeriodReader(invoices: BillInvoiceLink = SalesInvoiceBillInvoiceLink()): DsfinvkPeriodReader = DsfinvkPeriodReader(testDsfinvkSources(invoices))

/**
 * The period [start] (inclusive) to [endExclusive] (exclusive) through [testDsfinvkPeriodReader], or null when no
 * closing was created in it: the closings of the range ([DsfinvkPeriodReader.closingsOnly]), then their period.
 */
fun testDsfinvkPeriod(
    start: LocalDateTime,
    endExclusive: LocalDateTime,
): DsfinvkPeriod? {
    val reader = testDsfinvkPeriodReader()
    val zBons = reader.closingsOnly(start, endExclusive)
    if (zBons.isEmpty()) return null
    return reader.load(zBons)
}

/** The export's period of exactly these closings, read through the engine (the line and business-case producers take it). */
fun List<ZBonRecord>.dsfinvkPeriod(): DsfinvkPeriod = testDsfinvkPeriodReader().load(this)
