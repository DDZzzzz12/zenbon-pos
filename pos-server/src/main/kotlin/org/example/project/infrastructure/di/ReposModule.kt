package org.example.project.infrastructure.di

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.example.project.catalog.ProductCategoryRepository
import org.example.project.core.config.OrderRotationCursorStore
import org.example.project.database.DatabaseFactory
import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.example.project.ecr.db.ProductCategoryRepositoryImpl
import org.example.project.features.allocation.data.repository.AllocationQueueRepositoryImpl
import org.example.project.features.allocation.data.repository.AllocationRepositoryImpl
import org.example.project.features.allocation.data.service.AllocationWriter
import org.example.project.features.allocation.domain.repository.AllocationQueueRepository
import org.example.project.features.allocation.domain.repository.AllocationRepository
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.audit.data.repository.EntryLogRepositoryImpl
import org.example.project.features.audit.data.repository.TransactionAuditRepositoryImpl
import org.example.project.features.audit.domain.repository.AuditActorLookup
import org.example.project.features.audit.domain.repository.AuditWriteRepository
import org.example.project.features.audit.domain.repository.EntryLogRepository
import org.example.project.features.audit.domain.repository.TransactionAuditRepository
import org.example.project.features.bank.data.repository.BankAccountRepositoryImpl
import org.example.project.features.bank.domain.repository.BankAccountRepository
import org.example.project.features.bill.data.repository.BillNumberSequenceRepositoryImpl
import org.example.project.features.bill.data.repository.BillPromotionRepositoryImpl
import org.example.project.features.bill.data.repository.BillRepositoryImpl
import org.example.project.features.bill.data.repository.BillVatDetailRepositoryImpl
import org.example.project.features.bill.data.service.BillNumberAllocator
import org.example.project.features.bill.domain.repository.BillNumberSequenceRepository
import org.example.project.features.bill.domain.repository.BillPromotionRepository
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.repository.BillVatDetailRepository
import org.example.project.features.bill.mapper.BillRelationLoader
import org.example.project.features.bill.mapper.BillViews
import org.example.project.features.cardTerminal.data.repository.CardSettlementRepositoryImpl
import org.example.project.features.cardTerminal.data.repository.CardTerminalRepositoryImpl
import org.example.project.features.cardTerminal.data.repository.CardTransactionRepositoryImpl
import org.example.project.features.cardTerminal.domain.repository.CardSettlementRepository
import org.example.project.features.cardTerminal.domain.repository.CardTerminalRepository
import org.example.project.features.cardTerminal.domain.repository.CardTransactionRepository
import org.example.project.features.changelog.data.repository.ChangelogRepositoryImpl
import org.example.project.features.changelog.domain.repository.ChangelogRepository
import org.example.project.features.contract.data.repository.ContractRepositoryImpl
import org.example.project.features.contract.domain.repository.ContractRepository
import org.example.project.features.customer.data.repository.CustomerAddressRepositoryImpl
import org.example.project.features.customer.data.repository.CustomerRepositoryImpl
import org.example.project.features.customer.domain.repository.CustomerAddressRepository
import org.example.project.features.customer.domain.repository.CustomerRepository
import org.example.project.features.customexport.data.repository.ExportDefinitionRepositoryImpl
import org.example.project.features.customexport.data.repository.ExportQueryRepository
import org.example.project.features.customexport.domain.repository.ExportDefinitionRepository
import org.example.project.features.debtor.data.repository.DebtorRepositoryImpl
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.document.data.repository.BankStatementRecordRepositoryImpl
import org.example.project.features.document.data.repository.DocumentRecordRepositoryImpl
import org.example.project.features.document.data.repository.InvoiceRecordRepositoryImpl
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.employee.data.repository.EmployeeInfoRepositoryImpl
import org.example.project.features.employee.data.repository.EmployeeRepositoryImpl
import org.example.project.features.employee.data.repository.PermissionGroupRepositoryImpl
import org.example.project.features.employee.data.repository.WorkScheduleRepositoryImpl
import org.example.project.features.employee.domain.repository.EmployeeInfoRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.employee.domain.repository.PermissionGroupRepository
import org.example.project.features.employee.domain.repository.WorkScheduleRepository
import org.example.project.features.kassenbuch.data.repository.CashBookCloseRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.ZBonCloseReaderImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchEntryWriter
import org.example.project.features.kassenbuch.domain.repository.CashBookCloseRepository
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.repository.ZBonCloseReader
import org.example.project.features.kassenbuch.domain.service.KassenbuchEntryViewLoader
import org.example.project.features.matching.data.repository.MatchCandidateRepositoryImpl
import org.example.project.features.matching.domain.repository.MatchCandidateRepository
import org.example.project.features.openinghours.data.repository.OpeningHoursRepositoryImpl
import org.example.project.features.openinghours.domain.repository.OpeningHoursRepository
import org.example.project.features.order.data.repository.CancellationRepositoryImpl
import org.example.project.features.order.data.repository.ItemTransferRepositoryImpl
import org.example.project.features.order.data.repository.OrderItemRepositoryImpl
import org.example.project.features.order.data.repository.OrderNumberSequenceRepositoryImpl
import org.example.project.features.order.data.repository.OrderRepositoryImpl
import org.example.project.features.order.data.service.OrderNumberAllocator
import org.example.project.features.order.domain.repository.CancellationRepository
import org.example.project.features.order.domain.repository.ItemTransferRepository
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.order.domain.repository.OrderNumberSequenceRepository
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.features.order.mapper.OrderResponses
import org.example.project.features.partner.data.repository.BusinessPartnerRepositoryImpl
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import org.example.project.features.payment.data.repository.PaymentRepositoryImpl
import org.example.project.features.payment.data.repository.PaymentTypeRepositoryImpl
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.pfand.data.repository.PfandBackingProductRepositoryImpl
import org.example.project.features.pfand.data.repository.PfandTypeRepositoryImpl
import org.example.project.features.pfand.domain.repository.PfandBackingProductRepository
import org.example.project.features.pfand.domain.repository.PfandTypeRepository
import org.example.project.features.printer.data.repository.PrintJobHistoryRepositoryImpl
import org.example.project.features.printer.data.repository.PrinterConfigurationRepositoryImpl
import org.example.project.features.printer.data.repository.PrinterLocationRepositoryImpl
import org.example.project.features.printer.domain.repository.PrintJobHistoryRepository
import org.example.project.features.printer.domain.repository.PrinterConfigurationRepository
import org.example.project.features.printer.domain.repository.PrinterLocationRepository
import org.example.project.features.product.data.repository.ChoiceGroupRepositoryImpl
import org.example.project.features.product.data.repository.FavouriteProductRepositoryImpl
import org.example.project.features.product.data.repository.ProductChoiceGroupRepositoryImpl
import org.example.project.features.product.data.repository.ProductExtrasAssignmentRepositoryImpl
import org.example.project.features.product.data.repository.ProductExtrasRepositoryImpl
import org.example.project.features.product.data.repository.ProductRepositoryImpl
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.repository.FavouriteProductRepository
import org.example.project.features.product.domain.repository.ProductChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductExtrasAssignmentRepository
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.reservation.data.repository.ReservationRepositoryImpl
import org.example.project.features.reservation.data.repository.ReservationRuleRepositoryImpl
import org.example.project.features.reservation.data.repository.ReservationTableAssignmentRepositoryImpl
import org.example.project.features.reservation.domain.repository.ReservationRepository
import org.example.project.features.reservation.domain.repository.ReservationRuleRepository
import org.example.project.features.reservation.domain.repository.ReservationTableAssignmentRepository
import org.example.project.features.salesinvoice.data.repository.ArNumberSequenceRepositoryImpl
import org.example.project.features.salesinvoice.data.repository.SalesInvoiceRecordRepositoryImpl
import org.example.project.features.salesinvoice.data.service.BillInvoiceSourceImpl
import org.example.project.features.salesinvoice.data.service.BillTseSnapshotReader
import org.example.project.features.salesinvoice.domain.repository.ArNumberSequenceRepository
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
import org.example.project.features.salesinvoice.domain.service.BillInvoiceSource
import org.example.project.features.scheduler.data.repository.JobExecutionRepositoryImpl
import org.example.project.features.scheduler.data.repository.ScheduledJobRepositoryImpl
import org.example.project.features.scheduler.domain.repository.JobExecutionRepository
import org.example.project.features.scheduler.domain.repository.ScheduledJobRepository
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.data.repository.ConfigurationRepositoryImpl
import org.example.project.features.setup.data.repository.ShopInfoRepositoryImpl
import org.example.project.features.setup.data.repository.VatRepositoryImpl
import org.example.project.features.setup.domain.repository.ConfigurationContributor
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.features.statistics.data.repository.StatisticsRepositoryImpl
import org.example.project.features.statistics.domain.repository.StatisticsRepository
import org.example.project.features.supplier.data.repository.SupplierRepositoryImpl
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.features.table.data.repository.CombinableTablesRepositoryImpl
import org.example.project.features.table.data.repository.LocationTypeRepositoryImpl
import org.example.project.features.table.data.repository.RTableRepositoryImpl
import org.example.project.features.table.data.repository.RoomElementRepositoryImpl
import org.example.project.features.table.data.repository.TableSessionRepositoryImpl
import org.example.project.features.table.data.service.TableSessionLifecycle
import org.example.project.features.table.domain.repository.CombinableTablesRepository
import org.example.project.features.table.domain.repository.LocationTypeRepository
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.RoomElementRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.table.mapper.TableSessionResponses
import org.example.project.features.terminal.data.repository.TerminalPairingCodeRepositoryImpl
import org.example.project.features.terminal.data.repository.TerminalRepositoryImpl
import org.example.project.features.terminal.domain.repository.TerminalPairingCodeRepository
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.timetracking.data.repository.CostCenterRepositoryImpl
import org.example.project.features.timetracking.data.repository.TimeApprovalRepositoryImpl
import org.example.project.features.timetracking.data.repository.TimeBreakRepositoryImpl
import org.example.project.features.timetracking.data.repository.TimeEntryRepositoryImpl
import org.example.project.features.timetracking.data.repository.WageTypeRepositoryImpl
import org.example.project.features.timetracking.domain.repository.CostCenterRepository
import org.example.project.features.timetracking.domain.repository.TimeApprovalRepository
import org.example.project.features.timetracking.domain.repository.TimeBreakRepository
import org.example.project.features.timetracking.domain.repository.TimeEntryRepository
import org.example.project.features.timetracking.domain.repository.WageTypeRepository
import org.example.project.features.tse.data.repository.TseLateSigningRepositoryImpl
import org.example.project.features.tse.data.repository.TseSigningQueueRepositoryImpl
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.features.tse.domain.repository.TseLateSigningRepository
import org.example.project.features.tse.domain.repository.TseSigningQueueRepository
import org.example.project.features.tse.domain.repository.TseTransactionReader
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.features.voucher.data.repository.VoucherRedeemRepositoryImpl
import org.example.project.features.voucher.data.repository.VoucherRepositoryImpl
import org.example.project.features.voucher.data.service.VoucherProvisioning
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.zBon.data.repository.EmployeeTipPayoutRepositoryImpl
import org.example.project.features.zBon.data.repository.ZBonRecordRepositoryImpl
import org.example.project.features.zBon.data.repository.ZBonSummaryRepositoryImpl
import org.example.project.features.zBon.domain.repository.EmployeeTipPayoutRepository
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.features.zBon.domain.repository.ZBonSummaryRepository
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.log.AuditBridge
import org.koin.core.module.Module
import org.koin.core.module.dsl.bind
import org.koin.core.module.dsl.singleOf
import org.koin.core.qualifier.named
import org.koin.dsl.binds
import org.koin.dsl.module
import kotlin.time.Clock

/** The repository layer on the process's one engine; bound when the first repository is resolved, i.e. after `initDB`. */
val reposModule: Module = reposModuleOn { DatabaseFactory.engine() }

/**
 * The repository layer on the [DatabaseEngine] [engine] builds: every SQLDelight repository, the [Transactor] and the
 * legacy audit helpers ([AuditBridge]) run on it. Production uses [reposModule]; a test may pass another engine, e.g.
 * the host `TestDb`'s.
 */
fun reposModuleOn(engine: () -> DatabaseEngine): Module =
    module {
        // Repository Layer - Data Access Layer implementations
        singleOf(::EmployeeRepositoryImpl) { bind<EmployeeRepository>() }
        single<PermissionGroupRepository> { PermissionGroupRepositoryImpl(get()) }
        singleOf(::EmployeeInfoRepositoryImpl) { bind<EmployeeInfoRepository>() }
        singleOf(::WorkScheduleRepositoryImpl) { bind<WorkScheduleRepository>() }
        singleOf(::ShopInfoRepositoryImpl) { bind<ShopInfoRepository>() }
        single<OrderNumberSequenceRepository> { OrderNumberSequenceRepositoryImpl(get()) }
        single { OrderNumberAllocator(get(), get()) }
        single<OrderRepository> { OrderRepositoryImpl(get(), ::currentTimeStamp) }
        single<ProductRepository> { ProductRepositoryImpl(get(), ::currentTimeStamp) }
        single<PfandTypeRepository> { PfandTypeRepositoryImpl(get(), ::currentTimeStamp) }
        single<PfandBackingProductRepository> { PfandBackingProductRepositoryImpl(get(), get(), ::currentTimeStamp) }
        singleOf(::ChangelogRepositoryImpl) { bind<ChangelogRepository>() }
        // Database framework (:platform-db): SQLDelight repositories and the Transactor run on the PostgresEngine
        // DatabaseFactory built at boot.
        // The legacy static audit helpers (AuditBridge) get the same engine.
        single<DatabaseEngine> { engine().also(AuditBridge::install) }
        single<Transactor> { get<DatabaseEngine>().transactor }
        single<ProductCategoryRepository> { ProductCategoryRepositoryImpl(get(), ::currentTimeStamp) }
        single<ProductExtrasRepository> { ProductExtrasRepositoryImpl(get(), ::currentTimeStamp) }
        single<ProductExtrasAssignmentRepository> { ProductExtrasAssignmentRepositoryImpl(get(), ::currentTimeStamp) }
        single<ChoiceGroupRepository> { ChoiceGroupRepositoryImpl(get(), ::currentTimeStamp) }
        single<ProductChoiceGroupRepository> { ProductChoiceGroupRepositoryImpl(get(), ::currentTimeStamp) }
        single<FavouriteProductRepository> { FavouriteProductRepositoryImpl(get()) }
        single<RTableRepository> { RTableRepositoryImpl(get(), ::currentTimeStamp) }
        single<TableSessionRepository> { TableSessionRepositoryImpl(get(), ::currentTimeStamp) }
        // The SQL session lifecycle (open, complete, end, move) on the caller's transaction.
        single { TableSessionLifecycle(get(), get(), get()) }
        single { TableSessionResponses(get(), get(), get()) }
        single { OrderResponses(get(), get(), get()) }
        single<RoomElementRepository> { RoomElementRepositoryImpl(get(), ::currentTimeStamp) }
        // The signer's tse_transaction repository; one instance is also the TSE transaction read port of ecr and
        // accounting (:ecr-data), implemented by fiscal on the engine.
        single { TseTransactionRepositoryImpl(get()) } binds arrayOf(TseTransactionRepository::class, TseTransactionReader::class)
        single<KassenbuchRecordRepository> { KassenbuchRecordRepositoryImpl(get()) }
        single<CashBookRecordRepository> { CashBookRecordRepositoryImpl(get(), ::currentTimeStamp) }
        single<CashBookCloseRepository> { CashBookCloseRepositoryImpl(get()) }
        single<ZBonCloseReader> { ZBonCloseReaderImpl(get()) }
        single<EmployeeTipPayoutRepository> { EmployeeTipPayoutRepositoryImpl(get()) }
        single<ZBonRecordRepository> { ZBonRecordRepositoryImpl(get()) }
        single<ZBonSummaryRepository> { ZBonSummaryRepositoryImpl(get()) }
        // The batched Kassenbuch entry view; no default anywhere, because its payment-type read is ecr's.
        single { KassenbuchEntryViewLoader(get(), get(), get(), get(), get(), get()) }
        singleOf(::VatRepositoryImpl) { bind<VatRepository>() }
        single<PaymentTypeRepository> { PaymentTypeRepositoryImpl(get(), ::currentTimeStamp) }
        // The one Kassenbuch row writer and Beleg-Nr source.
        single { KassenbuchEntryWriter(get(), get(), get(), ::currentTimeStamp) }
        single<VoucherRepository> { VoucherRepositoryImpl(get(), ::currentTimeStamp) }
        single<VoucherRedeemRepository> { VoucherRedeemRepositoryImpl(get(), ::currentTimeStamp) }
        single<BillNumberSequenceRepository> { BillNumberSequenceRepositoryImpl(get()) }
        single { BillNumberAllocator(get(), get()) }
        single<BillRepository> { BillRepositoryImpl(get(), get()) }
        single<BillVatDetailRepository> { BillVatDetailRepositoryImpl(get()) }
        single<PaymentRepository> { PaymentRepositoryImpl(get()) }
        single<BillPromotionRepository> { BillPromotionRepositoryImpl(get()) }
        // The bill read model: relation links and views from records, on the caller's transaction.
        single { BillRelationLoader(get(), get()) }
        single { BillViews(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        single<OrderItemRepository> { OrderItemRepositoryImpl(get(), ::currentTimeStamp) }
        single<CancellationRepository> { CancellationRepositoryImpl(get(), ::currentTimeStamp) }
        single<ItemTransferRepository> { ItemTransferRepositoryImpl(get(), ::currentTimeStamp) }
        singleOf(::StatisticsRepositoryImpl) { bind<StatisticsRepository>() }
        single<EntryLogRepository> { EntryLogRepositoryImpl(get()) }
        single<TransactionAuditRepository> { TransactionAuditRepositoryImpl(get()) }
        single<AuditWriteRepository> { AuditWriteRepositoryImpl(get()) }
        single<AuditActorLookup> { AuditActorLookupImpl(get()) }

        // Customer Management repositories
        single<CustomerRepository> { CustomerRepositoryImpl(get(), ::currentTimeStamp) }
        single<CustomerAddressRepository> { CustomerAddressRepositoryImpl(get(), ::currentTimeStamp) }

        // Configuration Repository (key-value storage)
        single<ConfigurationContributor>(qualifier = named("voucher")) { VoucherProvisioning(get(), get(), get(), get(), get()) }
        single<ConfigurationRepository> { ConfigurationRepositoryImpl(get(), getAll<ConfigurationContributor>()) }
        // The rotation cursor on the caller's transaction (the rotation pick runs inside the open's transaction).
        single { OrderRotationCursorStore(get(), get(), get()) }

        // Printer repositories
        single<PrinterConfigurationRepository> { PrinterConfigurationRepositoryImpl(get()) }
        single<PrintJobHistoryRepository> { PrintJobHistoryRepositoryImpl(get()) }
        single<PrinterLocationRepository> { PrinterLocationRepositoryImpl(get()) }

        // Document Management repositories
        single<DocumentRecordRepository> { DocumentRecordRepositoryImpl(get()) { Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()) } }
        // The normalized incoming-invoice aggregate on :platform-db.
        single<InvoiceRecordRepository> { InvoiceRecordRepositoryImpl(get()) { Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()) } }
        // The normalized bank-statement aggregate on :platform-db.
        single<BankStatementRecordRepository> {
            BankStatementRecordRepositoryImpl(get()) { Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()) }
        }

        // Supplier (creditor) master data repository; its party half goes through BusinessPartnerRepository.
        single<SupplierRepository> { SupplierRepositoryImpl(get(), ::currentTimeStamp, get()) }

        // The party both accounting roles point at: every party write (create, identity edit, merge pointer)
        // and the duplicate suggestions.
        single<BusinessPartnerRepository> { BusinessPartnerRepositoryImpl(get(), ::currentTimeStamp) }

        // Our own bank accounts
        single<BankAccountRepository> { BankAccountRepositoryImpl(get(), ::currentTimeStamp) }

        // Outgoing invoices: debtor master data, the invoice root and the §14 number counter.
        single<DebtorRepository> { DebtorRepositoryImpl(get(), ::currentTimeStamp, get()) }
        singleOf(::ArNumberSequenceRepositoryImpl) { bind<ArNumberSequenceRepository>() }
        single<SalesInvoiceRecordRepository> { SalesInvoiceRecordRepositoryImpl(get(), ::currentTimeStamp, get()) }
        // The bill facts port: ecr's record repositories plus the fiscal TSE record read.
        single { BillTseSnapshotReader(get()) }
        single<BillInvoiceSource> { BillInvoiceSourceImpl(get(), get(), get(), get(), get(), get(), get(), get()) }

        // Payment allocations on :platform-db. AllocationWriter is the only supported way to add or remove one:
        // it writes the allocation and both residuals in the caller's transaction, under the engine's WriteLock
        // (AccountingLocks.ALLOCATION_LEDGER; on PostgreSQL: pg_advisory_xact_lock).
        single<AllocationRepository> { AllocationRepositoryImpl(get(), ::currentTimeStamp) }
        single<AllocationQueueRepository> { AllocationQueueRepositoryImpl(get(), get(), get(), get(), get(), get()) }
        single { AllocationWriter(get(), get(), get(), get(), get(), get<DatabaseEngine>().writeLock) }
        // The match ladder's candidate reads on :platform-db (read-only; the residuals stay with AllocationWriter).
        single<MatchCandidateRepository> { MatchCandidateRepositoryImpl(get()) }

        // Recurring obligations and their expected payments.
        single<ContractRepository> { ContractRepositoryImpl(get(), ::currentTimeStamp) }

        // TSE Signing Queue repository (for Nachsignieren - late signing)
        single<TseSigningQueueRepository> { TseSigningQueueRepositoryImpl(get()) }
        singleOf(::TseLateSigningRepositoryImpl) { bind<TseLateSigningRepository>() }

        // Terminal repository (for multi-client DSFinV-K compliance)
        singleOf(::TerminalRepositoryImpl) { bind<TerminalRepository>() }
        singleOf(::TerminalPairingCodeRepositoryImpl) { bind<TerminalPairingCodeRepository>() }

        // Time tracking repositories
        singleOf(::TimeEntryRepositoryImpl) { bind<TimeEntryRepository>() }
        singleOf(::TimeBreakRepositoryImpl) { bind<TimeBreakRepository>() }
        singleOf(::CostCenterRepositoryImpl) { bind<CostCenterRepository>() }
        singleOf(::WageTypeRepositoryImpl) { bind<WageTypeRepository>() }
        singleOf(::TimeApprovalRepositoryImpl) { bind<TimeApprovalRepository>() }

        // Custom export definitions
        singleOf(::ExportDefinitionRepositoryImpl) { bind<ExportDefinitionRepository>() }
        // The custom export's dynamic statements, rendered at run time and executed on the engine.
        single { ExportQueryRepository(get()) }

        // Reservation repositories
        single<ReservationRepository> { ReservationRepositoryImpl(get(), ::currentTimeStamp) }
        single<ReservationRuleRepository> { ReservationRuleRepositoryImpl(get(), ::currentTimeStamp) }

        // Opening hours repositories
        single<OpeningHoursRepository> { OpeningHoursRepositoryImpl(get()) }

        // Combinable tables repository
        single<CombinableTablesRepository> { CombinableTablesRepositoryImpl(get()) }

        // Location type repository
        single<LocationTypeRepository> { LocationTypeRepositoryImpl(get(), ::currentTimeStamp) }

        // Reservation table assignment repository
        // assigned_at keeps its host-zone clock (the repository's default)
        single<ReservationTableAssignmentRepository> { ReservationTableAssignmentRepositoryImpl(get()) }

        // Scheduler repositories
        single<ScheduledJobRepository> { ScheduledJobRepositoryImpl(get()) }
        single<JobExecutionRepository> { JobExecutionRepositoryImpl(get()) }

        // Card terminal repositories
        single<CardTerminalRepository> { CardTerminalRepositoryImpl(get(), ::currentTimeStamp) }
        single<CardTransactionRepository> { CardTransactionRepositoryImpl(get(), ::currentTimeStamp) }
        single<CardSettlementRepository> { CardSettlementRepositoryImpl(get(), ::currentTimeStamp) }
    }
