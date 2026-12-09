package org.example.project.testutils.seed.zbon

import org.example.project.core.config.IShopConfigurationManager
import org.example.project.db.DatabaseEngine
import org.example.project.features.cardTerminal.domain.service.CardSettlementService
import org.example.project.features.cardTerminal.domain.service.CardTerminalService
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.kassenbuch.data.service.KassenbuchEntryWriter
import org.example.project.features.product.domain.service.FavouriteProductService
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.features.tse.domain.service.TseSigningQueueService
import org.example.project.features.zBon.data.repository.EmployeeTipPayoutRepositoryImpl
import org.example.project.features.zBon.data.service.ZBonServiceImpl
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.billInvoiceLink
import org.example.project.testutils.seed.cashBookTransferService
import org.example.project.testutils.seed.closingTableRelease
import org.example.project.testutils.seed.drawerCashDerivation
import org.example.project.testutils.seed.employeeTipPayoutLedger
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.testutils.seed.kassenbuchTseSigner
import org.example.project.testutils.seed.openBusinessCheck
import org.example.project.testutils.seed.operationAuditor
import org.example.project.testutils.seed.transactionAuditService
import org.example.project.testutils.seed.tseVorgangSigner
import org.example.project.testutils.seed.zBonClosingRows
import org.example.project.testutils.seed.zBonViews
import java.lang.reflect.Proxy

/**
 * The collaborators a hand-built [ZBonServiceImpl] takes from the test rather than from the database (step 5 S4m):
 * the TSE, PDF, card-terminal and configuration ports. Every interface defaults to [notUsed], which fails when called;
 * a null [tseServiceFactory] is a factory over a [notUsed] sign client and signer. [kassenbuchTseServiceFactory] is the
 * factory the cash-book transfer leg's Kassenbuch signer gets (the H2 tests gave it its own, separate from the
 * closing's), the closing's when null.
 */
data class ZBonServicePorts(
    val configManager: IShopConfigurationManager = notUsed(),
    val tseServiceFactory: TseServiceFactory? = null,
    val kassenbuchTseServiceFactory: TseServiceFactory? = null,
    val tseSigningQueueService: TseSigningQueueService = notUsed(),
    val terminalRepository: TerminalRepository? = null,
    val pdfGenerationService: PdfGenerationService = notUsed(),
    val transferPdfGenerationService: PdfGenerationService = pdfGenerationService,
    val documentManagementService: DocumentManagementService = notUsed(),
    val favouriteProductService: FavouriteProductService = notUsed(),
    val cardTerminalService: CardTerminalService = notUsed(),
    val cardSettlementService: CardSettlementService = notUsed(),
)

/**
 * `ZBonServiceImpl` wired as the H2 tests wired it by hand (`testCashBookTransferService`, `testKassenbuchDocuments`,
 * `testZBonViews`, … on the engine), with every repository and record collaborator on this seed's engine and the
 * ports from [ports]. A null [ZBonServicePorts.terminalRepository] takes the production terminal repository.
 */
fun TestSeed.zBonService(ports: ZBonServicePorts = ZBonServicePorts()): ZBonServiceImpl {
    val engine = repository<DatabaseEngine>()
    val terminals = ports.terminalRepository ?: repository<TerminalRepository>()
    val closingFactory = ports.tseServiceFactory ?: TseServiceFactory(tseSignClient = notUsed(), signer = tseVorgangSigner(notUsed(), notUsed(), notUsed()))
    return ZBonServiceImpl(
        cashBookTransferService =
            cashBookTransferService(
                configManager = ports.configManager,
                terminalRepository = terminals,
                documents = kassenbuchDocuments(pdfGenerationService = ports.transferPdfGenerationService),
                tseSigner =
                    kassenbuchTseSigner(
                        configManager = ports.configManager,
                        tseServiceFactory = ports.kassenbuchTseServiceFactory ?: closingFactory,
                        tseSigningQueueService = ports.tseSigningQueueService,
                    ),
            ),
        tseServiceFactory = closingFactory,
        tseSigningQueueService = ports.tseSigningQueueService,
        terminalRepository = terminals,
        documents = kassenbuchDocuments(ports.pdfGenerationService, ports.documentManagementService),
        favouriteProductService = ports.favouriteProductService,
        configManager = ports.configManager,
        cardTerminalService = ports.cardTerminalService,
        cardSettlementService = ports.cardSettlementService,
        tableRelease = closingTableRelease(),
        invoices = billInvoiceLink(),
        kassenbuchWriter = repository<KassenbuchEntryWriter>(),
        drawer = drawerCashDerivation(),
        zBonRecords = repository<ZBonRecordRepository>(),
        tipLedger = employeeTipPayoutLedger(),
        openBusiness = openBusinessCheck(),
        views = zBonViews(),
        shops = repository<ShopInfoRepository>(),
        closingRows = zBonClosingRows(),
        auditor = operationAuditor(),
        engine = engine,
        kassenbuchRecords = repository(),
        employees = repository(),
        tipPayouts = EmployeeTipPayoutRepositoryImpl(engine),
        transactionAudit = transactionAuditService(),
    )
}

/**
 * A [T] whose every method throws an [UnsupportedOperationException] — an `Exception`, NOT the `NotImplementedError`
 * of [notUsed]: `createReport`'s PDF, favourites and ZVT-settlement steps are best-effort and swallow `Exception`, so a
 * collaborator a closing test does not care about must not fail the closing (the H2 tests' `bestEffortProxy`).
 */
inline fun <reified T : Any> bestEffort(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        throw UnsupportedOperationException("Stub: ${T::class.simpleName}.${method.name} is best-effort here")
    } as T

/** A [T] whose every method fails with "not used by this test" (`toString`/`hashCode`/`equals` answer). */
inline fun <reified T : Any> notUsed(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        when (method.name) {
            "toString" -> "NotUsed${T::class.simpleName}"
            "hashCode" -> 0
            "equals" -> false
            else -> throw NotImplementedError("Stub: ${T::class.simpleName}.${method.name} should not be called in this test")
        }
    } as T
