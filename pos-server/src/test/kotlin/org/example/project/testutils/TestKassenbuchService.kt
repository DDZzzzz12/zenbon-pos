package org.example.project.testutils

import org.example.project.core.config.IShopConfigurationManager
import org.example.project.database.DatabaseFactory
import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchDocumentLinks
import org.example.project.features.kassenbuch.data.service.KassenbuchEntryWriter
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchTseSigner
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.repository.ZBonCloseReader
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.kassenbuch.domain.service.KassenbuchEntryViewLoader
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.tse.data.repository.TseLateSigningRepositoryImpl
import org.example.project.features.tse.domain.repository.TseLateSigningRepository
import org.example.project.features.zBon.domain.DrawerCashDerivation
import org.example.project.features.zBon.domain.EmployeeTipPayoutLedger
import org.example.project.features.zBon.domain.repository.EmployeeTipPayoutRepository
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.currentTimeStamp

/**
 * The real Kassenbuch service, with its late-signing store, engine, Kassenbuch and cash-book stores and transactor on
 * the booted app's engine unless given. Every other collaborator is the caller's.
 */
@Suppress("LongParameterList") // the service's own collaborators, each passed through
fun testKassenbuchService(
    terminalRepository: TerminalRepository,
    documents: KassenbuchDocuments,
    configManager: IShopConfigurationManager,
    lateSigningRepository: TseLateSigningRepository = TseLateSigningRepositoryImpl(DatabaseFactory.engine()),
    engine: DatabaseEngine = DatabaseFactory.engine(),
    records: KassenbuchRecordRepository = KassenbuchRecordRepositoryImpl(DatabaseFactory.engine()),
    books: CashBookRecordRepository = CashBookRecordRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp),
    shops: ShopInfoRepository,
    views: KassenbuchEntryViewLoader,
    tx: Transactor = DatabaseFactory.engine().transactor,
    employees: EmployeeRepository,
    zBons: ZBonCloseReader,
    writer: KassenbuchEntryWriter,
    links: KassenbuchDocumentLinks,
    payouts: EmployeeTipPayoutRepository,
    signer: KassenbuchTseSigner,
    auditor: OperationAuditor,
    drawer: DrawerCashDerivation,
    zBonRecords: ZBonRecordRepository,
    tipLedger: EmployeeTipPayoutLedger,
): KassenbuchServiceImpl =
    KassenbuchServiceImpl(
        terminalRepository = terminalRepository,
        documents = documents,
        configManager = configManager,
        lateSigningRepository = lateSigningRepository,
        engine = engine,
        records = records,
        books = books,
        shops = shops,
        views = views,
        tx = tx,
        employees = employees,
        zBons = zBons,
        writer = writer,
        links = links,
        payouts = payouts,
        signer = signer,
        auditor = auditor,
        drawer = drawer,
        zBonRecords = zBonRecords,
        tipLedger = tipLedger,
    )
