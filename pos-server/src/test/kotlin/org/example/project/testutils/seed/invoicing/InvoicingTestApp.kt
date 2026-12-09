package org.example.project.testutils.seed.invoicing

import io.ktor.client.HttpClient
import io.ktor.server.routing.Route
import io.ktor.server.testing.ApplicationTestBuilder
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.db.DatabaseEngine
import org.example.project.features.salesinvoice.data.repository.ArNumberSequenceRepositoryImpl
import org.example.project.features.salesinvoice.data.service.SalesInvoiceServiceImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.koin.core.context.GlobalContext
import org.koin.core.module.Module
import org.koin.dsl.module
import java.io.File
import java.nio.file.Files

/**
 * [testDbApp] with the document storage pointed at a fresh temp directory (step 5 S4j): issuing or cancelling a sales
 * invoice archives a PDF, and the H2 versions of these tests wrote it into `OsUtils.getDefaultStorageDirectory()`.
 * The override is the one `SalesInvoiceIssueAtomicityTest` uses (`IShopConfigurationManager` delegating to the real
 * manager, only `getDocumentStoragePath` answered here); the directory is deleted afterwards, pass or fail.
 */
fun invoicingTestApp(
    setupData: (TestDbScope) -> Unit = {},
    extraRoutes: (Route.() -> Unit)? = null,
    overrides: List<Module> = emptyList(),
    block: suspend ApplicationTestBuilder.(client: HttpClient, db: TestDbScope) -> Unit,
) {
    val storage: File = Files.createTempDirectory("sales-invoice-storage").toFile()
    val config =
        object : IShopConfigurationManager by ShopConfigurationManager {
            override suspend fun getDocumentStoragePath(): String = storage.absolutePath
        }
    try {
        testDbApp(
            setupData = setupData,
            extraRoutes = extraRoutes,
            overrides = listOf(module { single<IShopConfigurationManager> { config } }) + overrides,
            block = block,
        )
    } finally {
        storage.deleteRecursively()
    }
}

/**
 * `SalesInvoiceServiceImpl` wired by hand from the running app's Koin, as the H2 tests built it (they passed an
 * the booted engine for the number sequence, the error classifier and the write lock; here it is the app's engine).
 */
fun appSalesInvoiceService(): SalesInvoiceServiceImpl {
    val koin = GlobalContext.get()
    val engine: DatabaseEngine = koin.get()
    return SalesInvoiceServiceImpl(
        numbers = ArNumberSequenceRepositoryImpl(engine),
        billFacts = koin.get(),
        configManager = koin.get(),
        allocationWriter = koin.get(),
        dbErrors = engine.errors,
        writeLock = engine.writeLock,
        invoices = koin.get(),
        debtors = koin.get(),
        shops = koin.get(),
        documents = koin.get(),
        tx = koin.get(),
        archiver = koin.get(),
        auditor = koin.get(),
        terminals = koin.get(),
        employees = koin.get(),
        clearingBills = koin.get(),
    )
}
