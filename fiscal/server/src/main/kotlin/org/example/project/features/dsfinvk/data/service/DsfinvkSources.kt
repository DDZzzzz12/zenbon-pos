package org.example.project.features.dsfinvk.data.service

import org.example.project.features.bill.domain.repository.BillPromotionRepository
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.repository.BillVatDetailRepository
import org.example.project.features.bill.domain.service.BillInvoiceLink
import org.example.project.features.customer.domain.repository.CustomerRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.order.domain.repository.CancellationRepository
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.promotion.domain.repository.PromotionRepository
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.tse.domain.repository.TseExportArchiveRepository
import org.example.project.features.tse.domain.repository.TseLateSigningRepository
import org.example.project.features.tse.domain.repository.TseTransactionReader
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.features.zBon.domain.repository.ZBonSummaryRepository

/**
 * Every repository the DSFinV-K export reads, as one parameter object: the closings and their summaries (fiscal), the
 * shop and its configuration (platform), the bills, orders, items, payments, vouchers and tables of the closings (ecr),
 * the staff and terminals that booked them (platform), the Kassenbuch and its books, the TSE transactions, the late
 * signing notes and the TSE archive register (fiscal), and the accounting port naming a till clearing's original bill.
 *
 * Each is a record repository working in the caller's transaction; [DsfinvkPeriodReader] loads a period through them.
 */
class DsfinvkSources(
    val zBons: ZBonRecordRepository,
    val summaries: ZBonSummaryRepository,
    val shops: ShopInfoRepository,
    val config: ConfigurationRepository,
    val bills: BillRepository,
    val vatDetails: BillVatDetailRepository,
    val payments: PaymentRepository,
    val paymentTypes: PaymentTypeRepository,
    val billPromotions: BillPromotionRepository,
    val promotions: PromotionRepository,
    val orders: OrderRepository,
    val orderItems: OrderItemRepository,
    val cancellations: CancellationRepository,
    val vouchers: VoucherRepository,
    val redeems: VoucherRedeemRepository,
    val sessions: TableSessionRepository,
    val tables: RTableRepository,
    val customers: CustomerRepository,
    val products: ProductRepository,
    val productExtras: ProductExtrasRepository,
    val vats: VatRepository,
    val employees: EmployeeRepository,
    val terminals: TerminalRepository,
    val kassenbuch: KassenbuchRecordRepository,
    val books: CashBookRecordRepository,
    val tse: TseTransactionReader,
    val tseTransactions: TseTransactionRepository,
    val lateSigning: TseLateSigningRepository,
    val archives: TseExportArchiveRepository,
    /** Names the original bill behind a till clearing's invoice, for its header reference (accounting port). */
    val invoices: BillInvoiceLink,
)
