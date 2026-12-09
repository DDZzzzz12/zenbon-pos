package org.example.project.testutils

import org.example.project.core.config.IShopConfigurationManager
import org.example.project.database.DatabaseFactory
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.CashBookTransferServiceImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchDocumentLinks
import org.example.project.features.kassenbuch.data.service.KassenbuchTseSigner
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.utils.formatter.currentTimeStamp

/**
 * A [CashBookTransferServiceImpl] on the engine: the record repositories, the row writer, the document links over
 * [documents], the employee repository and the audit trail are the production ones over the booted engine; the
 * collaborators a test varies are parameters.
 */
fun testCashBookTransferService(
    configManager: IShopConfigurationManager,
    terminalRepository: TerminalRepository,
    documents: KassenbuchDocuments,
    tseSigner: KassenbuchTseSigner,
): CashBookTransferServiceImpl {
    val engine = DatabaseFactory.engine()
    val records = KassenbuchRecordRepositoryImpl(engine)
    return CashBookTransferServiceImpl(
        books = CashBookRecordRepositoryImpl(engine, ::currentTimeStamp),
        records = records,
        writer = testKassenbuchEntryWriter(),
        links = KassenbuchDocumentLinks(records, documents),
        employees = testEmployeeRepository(),
        terminalRepository = terminalRepository,
        documents = documents,
        tseSigner = tseSigner,
        configManager = configManager,
        auditor = testOperationAuditor(),
        tx = engine.transactor,
        engine = engine,
        drawer = testDrawerCashDerivation(),
    )
}
