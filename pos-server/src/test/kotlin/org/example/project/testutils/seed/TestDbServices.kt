package org.example.project.testutils.seed

import kotlinx.serialization.json.Json
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.audit.data.repository.TransactionAuditRepositoryImpl
import org.example.project.features.audit.data.service.TransactionAuditServiceImpl
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.document.data.repository.DocumentRecordRepositoryImpl
import org.example.project.features.document.data.service.KassenbuchDocumentsImpl
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.employee.data.service.EmployeeInfoServiceImpl
import org.example.project.features.kassenbuch.data.repository.ZBonCloseReaderImpl
import org.example.project.features.kassenbuch.data.service.CashBookTransferServiceImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchDocumentLinks
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchTseSigner
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.kassenbuch.domain.service.KassenbuchEntryViewLoader
import org.example.project.features.setup.data.service.ShopInfoServiceImpl
import org.example.project.features.table.data.service.TableSessionLifecycle
import org.example.project.features.table.mapper.TableStatusCards
import org.example.project.features.terminal.data.repository.TerminalPairingCodeRepositoryImpl
import org.example.project.features.terminal.data.service.BrowserStationPolicy
import org.example.project.features.terminal.data.service.TerminalCapabilityResolver
import org.example.project.features.terminal.data.service.TerminalServiceImpl
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.tse.data.service.TseTerminalFiscalGateway
import org.example.project.features.tse.data.service.TseVorgangSigner
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.features.tse.domain.service.TseSigningQueueService
import org.example.project.features.tse.findings.TseExplanationRepositoryImpl
import org.example.project.features.zBon.data.repository.EmployeeTipPayoutRepositoryImpl
import org.example.project.features.zBon.data.service.ClosingTableRelease
import org.example.project.features.zBon.data.service.ZBonClosingRows
import org.example.project.features.zBon.data.service.ZBonOpening
import org.example.project.features.zBon.data.service.ZBonViews
import org.example.project.features.zBon.domain.DrawerCashDerivation
import org.example.project.features.zBon.domain.EmployeeTipPayoutLedger
import org.example.project.features.zBon.domain.FiscalShopIdentityGuard
import org.example.project.features.zBon.domain.KassenStammdatenSnapshot
import org.example.project.features.zBon.domain.OpenBusinessCheck
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.currentTimeStamp
import java.lang.reflect.Proxy

// The fiscal services the DSFinV-K, Z-Bon and Kassenbuch tests build by hand, on a TestSeed's engine (step 5, S4b): the
// TestDb twins of the bridge helpers in `testutils/TestClosingRules.kt`, `TestKassenbuchService.kt`,
// `TestKassenbuchDocuments.kt`, `TestCashBookTransferService.kt`, `TestTseVorgangSigner.kt`, `TestKassenbuchTseSigner.kt`,
// `TestShopInfoService.kt`, `TestEmployeeInfoService.kt`, `TestOperationAuditor.kt` and `TransactionAuditRows.kt`,
// wired the same way, with every repository resolved from the seed's `reposModuleOn { engine }` (or built on its engine
// where `ServicesModule` builds it).

private fun TestSeed.engine(): DatabaseEngine = repository()

fun TestSeed.operationAuditor(): OperationAuditor {
    val engine = engine()
    return OperationAuditor(engine.transactor, AuditWriteRepositoryImpl(engine), AuditActorLookupImpl(engine))
}

fun TestSeed.transactionAuditService(json: Json = Json): TransactionAuditServiceImpl {
    val engine = engine()
    return TransactionAuditServiceImpl(TransactionAuditRepositoryImpl(engine), AuditWriteRepositoryImpl(engine), engine.transactor, json)
}

fun TestSeed.drawerCashDerivation(): DrawerCashDerivation =
    DrawerCashDerivation(bills = repository(), vatDetails = repository(), payments = repository(), zBons = repository(), invoices = billInvoiceLink())

fun TestSeed.employeeTipPayoutLedger(): EmployeeTipPayoutLedger =
    EmployeeTipPayoutLedger(
        summaries = repository(),
        payouts = EmployeeTipPayoutRepositoryImpl(engine()),
        records = repository(),
        employees = repository(),
    )

fun TestSeed.kassenbuchEntryViewLoader(): KassenbuchEntryViewLoader =
    KassenbuchEntryViewLoader(repository(), repository(), ZBonCloseReaderImpl(engine()), repository(), repository(), repository())

fun TestSeed.zBonViews(): ZBonViews =
    ZBonViews(
        zBons = repository(),
        summaries = repository(),
        shops = repository(),
        employees = repository(),
        vats = repository(),
        paymentTypes = repository(),
        payments = repository(),
        vouchers = repository(),
        redeems = repository(),
        kassenbuch = repository(),
        kassenbuchViews = kassenbuchEntryViewLoader(),
        ledger = employeeTipPayoutLedger(),
    )

fun TestSeed.openBusinessCheck(): OpenBusinessCheck =
    OpenBusinessCheck(bills = repository(), records = repository(), books = repository(), zBons = repository())

fun TestSeed.kassenSources(): KassenStammdatenSnapshot.Sources =
    KassenStammdatenSnapshot.Sources(config = repository(), shops = repository(), zBons = repository(), terminals = repository())

fun TestSeed.zBonOpening(): ZBonOpening = ZBonOpening(sessions = repository(), kassenbuch = repository(), kassen = kassenSources())

fun TestSeed.zBonClosingRows(): ZBonClosingRows =
    ZBonClosingRows(
        opening = zBonOpening(),
        summaries = repository(),
        bills = repository(),
        orderItems = repository(),
        products = repository(),
        promotions = repository(),
        cancellations = repository(),
        orders = repository(),
        vouchers = repository(),
        redeems = repository(),
        sessions = repository(),
        vats = repository(),
    )

fun TestSeed.closingTableRelease(): ClosingTableRelease =
    ClosingTableRelease(
        repository(),
        repository(),
        TableSessionLifecycle(repository(), repository(), repository()),
        TableStatusCards(repository(), repository()),
    )

fun TestSeed.shopInfoService(): ShopInfoServiceImpl {
    val engine = engine()
    return ShopInfoServiceImpl(
        repository = repository(),
        identityGuard = FiscalShopIdentityGuard(openBusinessCheck(), repository()),
        tx = engine.transactor,
        auditor = operationAuditor(),
    )
}

fun TestSeed.employeeInfoService(): EmployeeInfoServiceImpl =
    EmployeeInfoServiceImpl(employeeInfoRepository = repository(), employeeRepository = repository(), tx = repository(), auditor = operationAuditor())

/** `testKassenbuchDocuments`: the PDF and document services fail when called unless given. */
fun TestSeed.kassenbuchDocuments(
    pdfGenerationService: PdfGenerationService = notUsed(),
    documentManagementService: DocumentManagementService = notUsed(),
): KassenbuchDocuments =
    KassenbuchDocumentsImpl(pdfGenerationService, documentManagementService, DocumentRecordRepositoryImpl(engine(), ::currentTimeStamp), repository())

fun TestSeed.kassenbuchDocumentLinks(documents: KassenbuchDocuments = kassenbuchDocuments()): KassenbuchDocumentLinks =
    KassenbuchDocumentLinks(repository(), documents)

fun TestSeed.tseVorgangSigner(
    provider: TseSignProvider,
    repository: TseTransactionRepository = repository(),
    auditService: TransactionAuditService = transactionAuditService(),
    tx: Transactor = repository(),
): TseVorgangSigner = TseVorgangSigner(provider, repository, auditService, TseExplanationRepositoryImpl(engine(), ::currentTimeStamp), tx)

fun TestSeed.kassenbuchTseSigner(
    configManager: IShopConfigurationManager,
    tseServiceFactory: TseServiceFactory,
    tseSigningQueueService: TseSigningQueueService,
    transactionAudit: TransactionAuditService = transactionAuditService(Json),
): KassenbuchTseSigner = KassenbuchTseSigner(configManager, tseServiceFactory, tseSigningQueueService, repository(), repository(), transactionAudit)

/** `testKassenbuchService` with every collaborator but the four a test chooses on this seed's engine. */
fun TestSeed.kassenbuchService(
    terminalRepository: TerminalRepository = repository(),
    documents: KassenbuchDocuments,
    configManager: IShopConfigurationManager,
    signer: KassenbuchTseSigner,
): KassenbuchServiceImpl =
    KassenbuchServiceImpl(
        terminalRepository = terminalRepository,
        documents = documents,
        configManager = configManager,
        lateSigningRepository = repository(),
        engine = engine(),
        records = repository(),
        books = repository(),
        shops = repository(),
        views = kassenbuchEntryViewLoader(),
        tx = repository(),
        employees = repository(),
        zBons = ZBonCloseReaderImpl(engine()),
        writer = repository(),
        links = kassenbuchDocumentLinks(documents),
        payouts = EmployeeTipPayoutRepositoryImpl(engine()),
        signer = signer,
        auditor = operationAuditor(),
        drawer = drawerCashDerivation(),
        zBonRecords = repository(),
        tipLedger = employeeTipPayoutLedger(),
    )

fun TestSeed.cashBookTransferService(
    configManager: IShopConfigurationManager,
    terminalRepository: TerminalRepository = repository(),
    documents: KassenbuchDocuments,
    tseSigner: KassenbuchTseSigner,
): CashBookTransferServiceImpl =
    CashBookTransferServiceImpl(
        books = repository(),
        records = repository(),
        writer = repository(),
        links = kassenbuchDocumentLinks(documents),
        employees = repository(),
        terminalRepository = terminalRepository,
        documents = documents,
        tseSigner = tseSigner,
        configManager = configManager,
        auditor = operationAuditor(),
        tx = repository(),
        engine = engine(),
        drawer = drawerCashDerivation(),
    )

/** `snapshotKassenStammdaten`: closing [zBonId] gets shop [shopId]'s Kassen and terminal snapshot now, as a closing takes it. */
fun TestSeed.snapshotKassenStammdaten(
    zBonId: Long,
    shopId: Long,
) = write {
    val zBons = repository<org.example.project.features.zBon.domain.repository.ZBonRecordRepository>()
    zBons.fillKassenStammdaten(listOf(zBonId), KassenStammdatenSnapshot.kassenFor(shopId, repository(), currentTimeStamp()))
    zBons.insertStammTerminals(zBonId, KassenStammdatenSnapshot.terminalRows(repository<TerminalRepository>()))
}

/** `swVersionTestTerminalService`:the terminal service with its TSE admin port unused, on this seed's engine. */
fun TestSeed.swVersionTerminalService(): TerminalServiceImpl {
    val terminals = repository<TerminalRepository>()
    return TerminalServiceImpl(
        repository = terminals,
        pairingCodeRepository = TerminalPairingCodeRepositoryImpl(engine()),
        fiscalGateway = TseTerminalFiscalGateway(notUsed<TseAdminProvider>(), repository(), repository(), kassenSources()),
        configManager = ShopConfigurationManager,
        capabilityResolver = TerminalCapabilityResolver(terminals, repository()),
        browserStationPolicy = BrowserStationPolicy(ShopConfigurationManager),
        tx = repository(),
        auditor = operationAuditor(),
    )
}

private inline fun <reified T : Any> notUsed(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        when (method.name) {
            "toString" -> "NotUsed${T::class.simpleName}"
            "hashCode" -> 0
            "equals" -> false
            else -> throw NotImplementedError("${T::class.simpleName}.${method.name} is not used by this test")
        }
    } as T
