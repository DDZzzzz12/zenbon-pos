package org.example.project.testutils

import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.database.DatabaseFactory
import org.example.project.features.allocation.data.repository.AllocationQueueRepositoryImpl
import org.example.project.features.allocation.data.repository.AllocationRepositoryImpl
import org.example.project.features.allocation.data.service.AllocationServiceImpl
import org.example.project.features.allocation.data.service.AllocationWriter
import org.example.project.features.bank.data.repository.BankAccountRepositoryImpl
import org.example.project.features.document.data.service.InvoiceStornoResolver
import org.example.project.features.finance.data.service.BookkeepingStartServiceImpl
import org.example.project.features.finance.domain.service.BookkeepingStartService
import org.example.project.features.salesinvoice.data.repository.SalesInvoiceRecordRepositoryImpl
import org.example.project.utils.formatter.currentTimeStamp

/** The production allocation repository over the engine, for tests that run inside `transaction {}`. */
fun testAllocationRepository() = AllocationRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp)

/** The production sales-invoice record repository over the engine. */
fun testSalesInvoiceRecordRepository() = SalesInvoiceRecordRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp)

/** The production [AllocationWriter] over the engine, taking its ledger key through the engine's lock. */
fun testAllocationWriter() =
    AllocationWriter(
        testAllocationRepository(),
        testInvoiceRecordRepository(),
        testSalesInvoiceRecordRepository(),
        testContractRepository(),
        testStatementRepository(),
        DatabaseFactory.engine().writeLock,
    )

/** The production allocation queue over the engine. */
fun testAllocationQueueRepository() =
    AllocationQueueRepositoryImpl(
        DatabaseFactory.engine(),
        testAllocationRepository(),
        testInvoiceRecordRepository(),
        testSalesInvoiceRecordRepository(),
        testContractRepository(),
        testStatementRepository(),
    )

/**
 * The production [AllocationServiceImpl] over the engine. Without a [bookkeepingStart] it uses a real
 * one, whose `cutoff()` stays null while no test sets a Buchungsbeginn, so nothing is filtered.
 */
fun testAllocationService(
    bookkeepingStart: BookkeepingStartService = BookkeepingStartServiceImpl(testConfigurationRepository(), testShopInfoRepository(), testTransactor()),
    configManager: IShopConfigurationManager = ShopConfigurationManager,
) = AllocationServiceImpl(
    queueRepository = testAllocationQueueRepository(),
    writer = testAllocationWriter(),
    allocationRepository = testAllocationRepository(),
    contractRepository = testContractRepository(),
    invoices = testInvoiceRecordRepository(),
    storno = InvoiceStornoResolver(testInvoiceRecordRepository()),
    statements = testStatementRepository(),
    salesInvoices = testSalesInvoiceRecordRepository(),
    bankAccounts = BankAccountRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp),
    bookkeepingStart = bookkeepingStart,
    configManager = configManager,
    auditor = testOperationAuditor(),
    tx = testTransactor(),
    writeLock = DatabaseFactory.engine().writeLock,
)
