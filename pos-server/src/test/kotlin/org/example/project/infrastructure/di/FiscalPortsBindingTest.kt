package org.example.project.infrastructure.di

import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.example.project.features.bill.data.service.BillSigner
import org.example.project.features.bill.domain.service.BillInvoiceLink
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.datevexportlog.data.service.MonthlyCloseDatevStatusImpl
import org.example.project.features.datevexportlog.domain.service.DatevExportLogService
import org.example.project.features.document.data.service.KassenbuchDocumentsImpl
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.dsfinvk.domain.service.DsfinvkExportService
import org.example.project.features.kassenbuch.data.service.KassenbuchTseSigner
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.CashBookCloseService
import org.example.project.features.kassenbuch.domain.service.CashBookTransferService
import org.example.project.features.kassenbuch.domain.service.DatevApExportService
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.features.monthlyclose.domain.service.MonthlyCloseDatevStatus
import org.example.project.features.monthlyclose.domain.service.MonthlyCloseFinancials
import org.example.project.features.monthlyclose.domain.service.MonthlyCloseService
import org.example.project.features.salesinvoice.data.service.ClearingBillWriter
import org.example.project.features.salesinvoice.data.service.SalesInvoiceBillInvoiceLink
import org.example.project.features.salesinvoice.data.service.SalesInvoiceServiceImpl
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceService
import org.example.project.features.statistics.data.service.MonthlyCloseFinancialsImpl
import org.example.project.features.statistics.domain.service.StatisticsService
import org.example.project.features.tse.data.service.TseSaleSigningGateway
import org.example.project.features.tse.data.service.TseVorgangSigner
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.service.TseSigningQueueService
import org.example.project.features.zBon.domain.service.ZBonService
import org.example.project.testutils.injectedValue
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.services.closeAudited
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.Koin
import org.koin.core.context.GlobalContext
import org.koin.core.error.InstanceCreationException
import org.koin.core.error.NoDefinitionFoundException
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.lang.reflect.Proxy
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Ports the fiscal area reaches accounting through must be bound by the production modules, and
 * injected with the very instances Koin holds (resolution alone would also pass for a second,
 * separately constructed implementation). Model: [EcrPortsBindingTest]. Each port is checked in an
 * isolated application over the production modules and again in the global graph `testApp` starts.
 *
 * The production `TseSignProvider` factory reads the global Koin context, which this isolated
 * application does not start; it is replaced by an inert stand-in (the Z-Bon and Kassenbuch services
 * build their TSE factory from it), so the test checks the document wiring, not the device.
 */
@DisplayName("Fiscal ports are bound by the production Koin modules")
@Tag("testdb")
class FiscalPortsBindingTest {
    private lateinit var scope: TestDbScope
    private lateinit var koin: Koin

    @BeforeEach
    fun start() {
        scope = TestDbScope.open()
        koin =
            koinApplication(createEagerInstances = false) {
                allowOverride(true)
                modules(
                    serializationModule,
                    httpClientModule,
                    reposModuleOn { scope.engine },
                    servicesModule,
                    module { single<TseSignProvider> { inertDevice() } },
                )
            }.koin
    }

    @AfterEach
    fun stop() {
        koin.close()
        scope.closeAudited()
    }

    @Test
    fun `the KassenbuchDocuments port is the accounting implementation over the document singletons`() {
        val documents = koin.get<KassenbuchDocuments>()
        assertIs<KassenbuchDocumentsImpl>(documents)
        assertSame(koin.get<PdfGenerationService>(), injectedValue(documents, "pdfGenerationService"))
        assertSame(koin.get<DocumentManagementService>(), injectedValue(documents, "documentManagementService"))
    }

    /**
     * Every fiscal consumer — the Kassenbuch service, both cash-book services and the Z-Bon closing — must hold the
     * Koin singleton. The entity Kassenbuch repository no longer holds the port: its link guard moved to
     * `KassenbuchDocumentLinks`.
     */
    @Test
    fun `Kassenbuch, cash-book and Z-Bon services use the KassenbuchDocuments singleton`() {
        val documents = koin.get<KassenbuchDocuments>()
        listOf<Any>(
            koin.get<KassenbuchService>(),
            koin.get<CashBookCloseService>(),
            koin.get<CashBookTransferService>(),
            koin.get<ZBonService>(),
        ).forEach { consumer ->
            val injected = injectedValue(consumer, "documents")
            assertNotNull(injected, "${consumer::class.simpleName} has no documents")
            assertSame(documents, injected, "${consumer::class.simpleName} must use the Koin KassenbuchDocuments singleton")
        }
    }

    /**
     * The clearing-bill original lookup (B2-3 A8): the DSFinV-K export (its header reference) and the
     * Z-Bon closing (its drawer derivation) read it through the ecr port, never the accounting model.
     * The export also takes the TSE admin provider, whose production factory reads the global Koin
     * context; it gets an inert stand-in like the signing device.
     */
    @Test
    fun `DSFinV-K export and Z-Bon closing use the BillInvoiceLink singleton`() {
        koin.loadModules(listOf(module { single<TseAdminProvider> { inert() } }), allowOverride = true)
        val link = koin.get<BillInvoiceLink>()
        assertIs<SalesInvoiceBillInvoiceLink>(link)
        listOf(exportSources(koin.get<DsfinvkExportService>()), koin.get<ZBonService>()).forEach { consumer ->
            val injected = injectedValue(consumer, "invoices")
            assertNotNull(injected, "${consumer::class.simpleName} has no invoices")
            assertSame(link, injected, "${consumer::class.simpleName} must use the Koin BillInvoiceLink singleton")
        }
    }

    /**
     * B2-4 A3, slice 7 Task 8: the till clearing signs its clearing bill through ecr's [BillSigner] (the one bill
     * signing path, the same instance the bill service holds), which signs through the fiscal sale-signing port,
     * never the TSE factory; every hop is the Koin singleton.
     */
    @Test
    fun `the sales-invoice service signs its clearing bill through BillSigner over the SaleSigningGateway singleton`() = assertClearingSigningChain(koin)

    /** The same wiring holds in the global graph every `testApp` test runs against (B2-3 A5 trap). */
    @Test
    fun `testApp signs the clearing bill through BillSigner over the SaleSigningGateway singleton`() =
        testDbApp { _, _ -> assertClearingSigningChain(GlobalContext.get()) }

    /** The DSFinV-K export holds its ports in its `DsfinvkSources` parameter object. */
    private fun exportSources(export: DsfinvkExportService): Any = checkNotNull(injectedValue(export, "sources")) { "the export has no sources" }

    private fun assertClearingSigningChain(koin: Koin) {
        val gateway = koin.get<SaleSigningGateway>()
        assertIs<TseSaleSigningGateway>(gateway)
        val invoices = koin.get<SalesInvoiceService>()
        assertIs<SalesInvoiceServiceImpl>(invoices)
        val writer = koin.get<ClearingBillWriter>()
        assertSame(writer, injectedValue(invoices, "clearingBills"))
        val signer = koin.get<BillSigner>()
        assertSame(signer, injectedValue(writer, "signer"))
        assertSame(signer, injectedValue(koin.get<BillService>(), "signer"), "one bill signing path")
        assertSame(gateway, injectedValue(signer, "saleSigning"))
    }

    /**
     * The other fiscal-to-accounting ports, checked the same way in the global graph `testApp` starts (the
     * production modules with real TSE providers, built from `GlobalContext`): every consumer above holds
     * the one Koin singleton of [KassenbuchDocuments], [BillInvoiceLink], [MonthlyCloseFinancials] and
     * [MonthlyCloseDatevStatus], each of which is the accounting/backoffice implementation.
     */
    @Test
    fun `testApp provides every fiscal port to its consumers`() =
        testDbApp { _, _ ->
            val global = GlobalContext.get()

            val documents = global.get<KassenbuchDocuments>()
            assertIs<KassenbuchDocumentsImpl>(documents)
            listOf<Any>(
                global.get<KassenbuchService>(),
                global.get<CashBookCloseService>(),
                global.get<CashBookTransferService>(),
                global.get<ZBonService>(),
            ).forEach { consumer ->
                assertSame(documents, injectedValue(consumer, "documents"), "${consumer::class.simpleName} documents")
            }

            val link = global.get<BillInvoiceLink>()
            assertIs<SalesInvoiceBillInvoiceLink>(link)
            listOf(exportSources(global.get<DsfinvkExportService>()), global.get<ZBonService>()).forEach { consumer ->
                assertSame(link, injectedValue(consumer, "invoices"), "${consumer::class.simpleName} invoices")
            }

            val financials = global.get<MonthlyCloseFinancials>()
            assertIs<MonthlyCloseFinancialsImpl>(financials)
            val datev = global.get<MonthlyCloseDatevStatus>()
            assertIs<MonthlyCloseDatevStatusImpl>(datev)
            val monthlyClose = global.get<MonthlyCloseService>()
            assertSame(financials, injectedValue(monthlyClose, "financials"))
            assertSame(datev, injectedValue(monthlyClose, "datevStatus"))
        }

    /**
     * The fiscal services and signers take their engine, transactor and stores from Koin, none of them a default of
     * its own: each resolves in the global graph `testApp` starts, and every engine and transactor it holds is the one
     * Koin singleton, never a second bridge engine built by the service.
     */
    @Test
    fun `fiscal services resolve with one engine`() =
        testDbApp { _, _ ->
            val global = GlobalContext.get()
            val engine = global.get<DatabaseEngine>()
            val tx = global.get<Transactor>()
            assertSame(engine.transactor, tx, "the Koin transactor is the engine's")

            val zBons = global.get<ZBonService>()
            val kassenbuch = global.get<KassenbuchService>()
            val queue = global.get<TseSigningQueueService>()
            val kassenbuchSigner = global.get<KassenbuchTseSigner>()
            val vorgangSigner = global.get<TseVorgangSigner>()

            assertSame(engine, injectedValue(zBons, "engine"), "ZBonServiceImpl engine")
            val closingSigner = checkNotNull(injectedValue(zBons, "tseSigner")) { "the Z-Bon service has no tseSigner" }
            assertSame(tx, injectedValue(closingSigner, "tx"), "ZBonServiceImpl's KassenbuchTseSigner tx")
            val closingKassenbuch = injectedValue(zBons, "kassenbuchRecords")
            assertSame(global.get<KassenbuchRecordRepository>(), closingKassenbuch, "ZBonServiceImpl kassenbuchRecords")
            assertSame(closingKassenbuch, injectedValue(closingSigner, "kassenbuch"), "ZBonServiceImpl's KassenbuchTseSigner kassenbuch")
            assertSame(engine, injectedValue(kassenbuch, "engine"), "KassenbuchServiceImpl engine")
            assertSame(tx, injectedValue(kassenbuch, "tx"), "KassenbuchServiceImpl tx")
            assertSame(tx, injectedValue(queue, "tx"), "TseSigningQueueServiceImpl tx")
            assertSame(vorgangSigner, injectedValue(queue, "signer"), "TseSigningQueueServiceImpl signer")
            assertSame(tx, injectedValue(kassenbuchSigner, "tx"), "KassenbuchTseSigner tx")
            assertSame(kassenbuchSigner, injectedValue(kassenbuch, "signer"), "KassenbuchServiceImpl signer")
            assertSame(tx, injectedValue(vorgangSigner, "tx"), "TseVorgangSigner tx")
        }

    @Test
    fun `the month-close financials port is the backoffice implementation over the statistics singleton`() {
        val financials = koin.get<MonthlyCloseFinancials>()
        assertIs<MonthlyCloseFinancialsImpl>(financials)
        assertSame(koin.get<StatisticsService>(), injectedValue(financials, "statisticsService"))
    }

    @Test
    fun `the month-close DATEV port is the accounting implementation over the export-log and AP-export singletons`() {
        val datev = koin.get<MonthlyCloseDatevStatus>()
        assertIs<MonthlyCloseDatevStatusImpl>(datev)
        assertSame(koin.get<DatevExportLogService>(), injectedValue(datev, "exportLogService"))
        assertSame(koin.get<DatevApExportService>(), injectedValue(datev, "apExportService"))
    }

    @Test
    fun `the month close uses both port singletons`() {
        val monthlyClose = koin.get<MonthlyCloseService>()
        assertSame(koin.get<MonthlyCloseFinancials>(), injectedValue(monthlyClose, "financials"))
        assertSame(koin.get<MonthlyCloseDatevStatus>(), injectedValue(monthlyClose, "datevStatus"))
    }

    /**
     * Review focus: a month close without a provider must fail when it is wired, never run and produce
     * an empty check. Removing a binding (loading a stand-in over it and unloading that again drops the
     * key) makes resolving the month close throw, naming the missing port.
     */
    @Test
    fun `the month close cannot be built when a month-close port has no implementation`() {
        val standIns =
            mapOf(
                MonthlyCloseFinancials::class to module { single<MonthlyCloseFinancials> { error("stand-in, never resolved") } },
                MonthlyCloseDatevStatus::class to module { single<MonthlyCloseDatevStatus> { error("stand-in, never resolved") } },
            )
        standIns.forEach { (port, standIn) ->
            val app =
                koinApplication(createEagerInstances = false) {
                    allowOverride(true)
                    modules(
                        serializationModule,
                        httpClientModule,
                        reposModuleOn { scope.engine },
                        servicesModule,
                        module { single<TseSignProvider> { inertDevice() } },
                    )
                }
            try {
                app.koin.loadModules(listOf(standIn), allowOverride = true)
                app.koin.unloadModules(listOf(standIn))
                assertFailsWith<NoDefinitionFoundException>("${port.simpleName} is unbound") { app.koin.get<Any>(port) }
                val failure = assertFailsWith<InstanceCreationException> { app.koin.get<MonthlyCloseService>() }
                val cause = generateSequence<Throwable>(failure) { it.cause }.firstOrNull { it is NoDefinitionFoundException }
                assertNotNull(cause, "the month close must fail on the missing ${port.simpleName}, got $failure")
                assertTrue(port.qualifiedName!! in cause.message.orEmpty(), cause.message)
            } finally {
                app.close()
            }
        }
    }

    private fun inertDevice(): TseSignProvider = inert()

    private inline fun <reified T : Any> inert(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (method.name) {
                "toString" -> "Inert${T::class.simpleName}"
                "hashCode" -> 0
                "equals" -> false
                else -> throw UnsupportedOperationException("${T::class.simpleName}.${method.name} is not used here")
            }
        } as T
}
