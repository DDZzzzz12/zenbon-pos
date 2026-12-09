package org.example.project.testutils.seed.closing

import org.example.project.core.config.IShopConfigurationManager
import org.example.project.db.Transactor
import org.example.project.features.kassenbuch.data.repository.ZBonCloseReaderImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchDocumentLinks
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchTseSigner
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.zBon.data.repository.EmployeeTipPayoutRepositoryImpl
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.drawerCashDerivation
import org.example.project.testutils.seed.employeeTipPayoutLedger
import org.example.project.testutils.seed.kassenbuchEntryViewLoader
import org.example.project.testutils.seed.operationAuditor

/**
 * `testKassenbuchService` with its full parameter list on a TestSeed's engine (step 5 S4h): S4b's
 * `TestSeed.kassenbuchService` fixes `records`, `tx` and `links` to the engine's own, and a few Kassenbuch tests replace
 * exactly those (a records repository that fails on cue, a counting transactor, links over that records repository).
 * Every other collaborator is the production class on the seed's engine, wired as `ServicesModule` wires it.
 */
@Suppress("LongParameterList") // the replaceable collaborators of the H2 helper
fun TestSeed.kassenbuchServiceOf(
    terminalRepository: TerminalRepository = repository(),
    documents: KassenbuchDocuments,
    configManager: IShopConfigurationManager,
    signer: KassenbuchTseSigner,
    records: KassenbuchRecordRepository = repository(),
    tx: Transactor = repository(),
    links: KassenbuchDocumentLinks = KassenbuchDocumentLinks(records, documents),
): KassenbuchServiceImpl {
    val engine = repository<org.example.project.db.DatabaseEngine>()
    return KassenbuchServiceImpl(
        terminalRepository = terminalRepository,
        documents = documents,
        configManager = configManager,
        lateSigningRepository = repository(),
        engine = engine,
        records = records,
        books = repository(),
        shops = repository(),
        views = kassenbuchEntryViewLoader(),
        tx = tx,
        employees = repository(),
        zBons = ZBonCloseReaderImpl(engine),
        writer = repository(),
        links = links,
        payouts = EmployeeTipPayoutRepositoryImpl(engine),
        signer = signer,
        auditor = operationAuditor(),
        drawer = drawerCashDerivation(),
        zBonRecords = repository(),
        tipLedger = employeeTipPayoutLedger(),
    )
}
