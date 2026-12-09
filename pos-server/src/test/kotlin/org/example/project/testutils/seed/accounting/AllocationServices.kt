package org.example.project.testutils.seed.accounting

import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.db.DatabaseEngine
import org.example.project.features.allocation.data.service.AllocationServiceImpl
import org.example.project.features.document.data.service.InvoiceStornoResolver
import org.example.project.features.finance.data.service.BookkeepingStartServiceImpl
import org.example.project.features.finance.domain.service.BookkeepingStartService
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.operationAuditor

/** The production Buchungsbeginn service on this engine; its `cutoff()` stays null while no test sets a date. */
fun TestSeed.bookkeepingStart(): BookkeepingStartService = BookkeepingStartServiceImpl(repository(), repository(), repository())

/**
 * The production [AllocationServiceImpl] on this engine, wired as `ServicesModule` wires it: the TestDb twin of
 * `testutils.testAllocationService` (step 5 S4i). Without a [bookkeepingStart] it uses a real one, which filters
 * nothing while no test sets a Buchungsbeginn.
 */
fun TestSeed.allocationService(
    bookkeepingStart: BookkeepingStartService = bookkeepingStart(),
    configManager: IShopConfigurationManager = ShopConfigurationManager,
): AllocationServiceImpl =
    AllocationServiceImpl(
        queueRepository = repository(),
        writer = repository(),
        allocationRepository = repository(),
        contractRepository = repository(),
        invoices = repository(),
        storno = InvoiceStornoResolver(repository()),
        statements = repository(),
        salesInvoices = repository(),
        bankAccounts = repository(),
        bookkeepingStart = bookkeepingStart,
        configManager = configManager,
        auditor = operationAuditor(),
        tx = repository(),
        writeLock = repository<DatabaseEngine>().writeLock,
    )
