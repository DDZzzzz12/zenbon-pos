package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.bill.data.repository.BillPromotionRepositoryImpl
import org.example.project.features.bill.data.repository.BillRepositoryImpl
import org.example.project.features.bill.data.repository.BillVatDetailRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.order.data.repository.CancellationRepositoryImpl
import org.example.project.features.order.data.repository.OrderItemRepositoryImpl
import org.example.project.features.order.data.repository.OrderRepositoryImpl
import org.example.project.features.payment.data.repository.PaymentRepositoryImpl
import org.example.project.features.product.data.repository.ProductRepositoryImpl
import org.example.project.features.salesinvoice.data.service.SalesInvoiceBillInvoiceLink
import org.example.project.features.setup.data.repository.VatRepositoryImpl
import org.example.project.features.table.data.repository.TableSessionRepositoryImpl
import org.example.project.features.voucher.data.repository.VoucherRedeemRepositoryImpl
import org.example.project.features.voucher.data.repository.VoucherRepositoryImpl
import org.example.project.features.zBon.data.repository.EmployeeTipPayoutRepositoryImpl
import org.example.project.features.zBon.data.repository.ZBonRecordRepositoryImpl
import org.example.project.features.zBon.data.repository.ZBonSummaryRepositoryImpl
import org.example.project.features.zBon.data.service.ZBonClosingRows
import org.example.project.features.zBon.data.service.ZBonOpening
import org.example.project.features.zBon.data.service.ZBonViews
import org.example.project.features.zBon.domain.DrawerCashDerivation
import org.example.project.features.zBon.domain.EmployeeTipPayoutLedger
import org.example.project.features.zBon.domain.KassenStammdatenSnapshot
import org.example.project.features.zBon.domain.KassenSwVersionSync
import org.example.project.features.zBon.domain.OpenBusinessCheck
import org.example.project.utils.formatter.currentTimeStamp

/**
 * The Z-Bon's record rules on the engine, for the tests that construct a service by hand: the production
 * repositories over the booted engine, as Koin wires them.
 */
fun testDrawerCashDerivation(): DrawerCashDerivation {
    val engine = DatabaseFactory.engine()
    return DrawerCashDerivation(
        bills = BillRepositoryImpl(engine),
        vatDetails = BillVatDetailRepositoryImpl(engine),
        payments = PaymentRepositoryImpl(engine),
        zBons = ZBonRecordRepositoryImpl(engine),
        invoices = SalesInvoiceBillInvoiceLink(),
    )
}

/** [EmployeeTipPayoutLedger] over the engine's record repositories. */
fun testEmployeeTipPayoutLedger(): EmployeeTipPayoutLedger {
    val engine = DatabaseFactory.engine()
    return EmployeeTipPayoutLedger(
        summaries = ZBonSummaryRepositoryImpl(engine),
        payouts = EmployeeTipPayoutRepositoryImpl(engine),
        records = KassenbuchRecordRepositoryImpl(engine),
        employees = testEmployeeRepository(),
    )
}

/** [ZBonViews] over the engine's record repositories, as Koin wires it. */
fun testZBonViews(): ZBonViews {
    val engine = DatabaseFactory.engine()
    return ZBonViews(
        zBons = ZBonRecordRepositoryImpl(engine),
        summaries = ZBonSummaryRepositoryImpl(engine),
        shops = testShopInfoRepository(),
        employees = testEmployeeRepository(),
        vats = testVatRepository(),
        paymentTypes = testPaymentTypeRepository(),
        payments = PaymentRepositoryImpl(engine),
        vouchers = VoucherRepositoryImpl(engine),
        redeems = VoucherRedeemRepositoryImpl(engine),
        kassenbuch = KassenbuchRecordRepositoryImpl(engine),
        kassenbuchViews = testKassenbuchEntryViewLoader(engine),
        ledger = testEmployeeTipPayoutLedger(),
    )
}

/** The closings as records, over the engine. */
fun testZBonRecordRepository(): ZBonRecordRepositoryImpl = ZBonRecordRepositoryImpl(DatabaseFactory.engine())

/** [OpenBusinessCheck] over the engine's record repositories. */
fun testOpenBusinessCheck(): OpenBusinessCheck {
    val engine = DatabaseFactory.engine()
    return OpenBusinessCheck(
        bills = BillRepositoryImpl(engine),
        records = KassenbuchRecordRepositoryImpl(engine),
        books = CashBookRecordRepositoryImpl(engine, ::currentTimeStamp),
        zBons = ZBonRecordRepositoryImpl(engine),
    )
}

/** The cash-register snapshot's record sources over the engine. */
fun testKassenSources(): KassenStammdatenSnapshot.Sources {
    val engine = DatabaseFactory.engine()
    return KassenStammdatenSnapshot.Sources(
        config = testConfigurationRepository(),
        shops = testShopInfoRepository(),
        zBons = ZBonRecordRepositoryImpl(engine),
        terminals = testTerminalRepository(),
    )
}

/** [KassenSwVersionSync] over the engine, as Koin wires it. */
fun testKassenSwVersionSync(): KassenSwVersionSync = KassenSwVersionSync(DatabaseFactory.engine().transactor, testKassenSources())

/** [ZBonOpening] over the engine, as Koin wires it: the closing's own producer of its `zbon` row. */
fun testZBonOpening(): ZBonOpening {
    val engine = DatabaseFactory.engine()
    return ZBonOpening(
        sessions = TableSessionRepositoryImpl(engine),
        kassenbuch = KassenbuchRecordRepositoryImpl(engine),
        kassen = testKassenSources(),
    )
}

/** [ZBonClosingRows] over the engine's record repositories, as Koin wires it. */
fun testZBonClosingRows(): ZBonClosingRows {
    val engine = DatabaseFactory.engine()
    return ZBonClosingRows(
        opening = testZBonOpening(),
        summaries = ZBonSummaryRepositoryImpl(engine),
        bills = BillRepositoryImpl(engine),
        orderItems = OrderItemRepositoryImpl(engine),
        products = ProductRepositoryImpl(engine),
        promotions = BillPromotionRepositoryImpl(engine),
        cancellations = CancellationRepositoryImpl(engine),
        orders = OrderRepositoryImpl(engine),
        vouchers = VoucherRepositoryImpl(engine),
        redeems = VoucherRedeemRepositoryImpl(engine),
        sessions = TableSessionRepositoryImpl(engine),
        vats = VatRepositoryImpl(engine),
    )
}
