package org.example.project.testutils.seed.fiscal

import kotlinx.serialization.json.Json
import org.example.project.db.Transactor
import org.example.project.features.audit.data.repository.TransactionAuditRepositoryImpl
import org.example.project.features.audit.data.service.TransactionAuditServiceImpl
import org.example.project.features.audit.domain.repository.AuditWriteRepository
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.bill.data.repository.BillNumberSequenceRepositoryImpl
import org.example.project.features.bill.data.repository.BillPromotionRepositoryImpl
import org.example.project.features.bill.data.repository.BillRepositoryImpl
import org.example.project.features.bill.data.repository.BillVatDetailRepositoryImpl
import org.example.project.features.bill.data.service.BillNumberAllocator
import org.example.project.features.order.data.repository.CancellationRepositoryImpl
import org.example.project.features.order.data.repository.ItemTransferRepositoryImpl
import org.example.project.features.order.data.repository.OrderItemRepositoryImpl
import org.example.project.features.order.data.repository.OrderRepositoryImpl
import org.example.project.features.payment.data.repository.PaymentRepositoryImpl
import org.example.project.features.terminal.data.repository.TerminalRepositoryImpl
import org.example.project.features.tse.data.repository.TseSigningQueueRepositoryImpl
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.features.tse.data.service.PendingSweepSources
import org.example.project.features.tse.data.service.TseOpenTanrExplainer
import org.example.project.features.tse.data.service.TsePendingSweeper
import org.example.project.features.tse.data.service.TseSigningQueueServiceImpl
import org.example.project.features.tse.data.service.TseVorgangSigner
import org.example.project.features.tse.data.service.TseVorgangStatusWriter
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.repository.TseExplanationRepository
import org.example.project.features.tse.domain.repository.TseLateSigningRepository
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.features.tse.domain.service.TseSigningQueueService
import org.example.project.features.tse.findings.TseExplanationRepositoryImpl
import org.example.project.testutils.TestBillRepositories
import org.example.project.testutils.TestOrderRepositories
import org.example.project.testutils.seed.TestDbScope
import org.example.project.utils.formatter.currentTimeStamp

/**
 * The TSE signing-queue wiring of `testutils.TestTseQueue`, `TestTseSigningQueueService`, `TestTseVorgangSigner` and
 * `TransactionAuditRows.testTransactionAuditService` on a [TestDbScope]'s engine (step 5 S4d): the same production
 * classes, wired as the server wires them, with every repository from the scope's `reposModuleOn` Koin
 * ([org.example.project.testutils.seed.TestSeed.repository]) instead of the Exposed bridge. A copy, not a change, of
 * those shared helpers (the parallel-safety rule); the H2 versions go when their last caller does.
 */
class FiscalWiring(
    private val db: TestDbScope,
) {
    private val engine get() = db.engine

    fun queueRepository(): TseSigningQueueRepositoryImpl = TseSigningQueueRepositoryImpl(engine)

    fun transactionRepository(): TseTransactionRepositoryImpl = TseTransactionRepositoryImpl(engine)

    fun explanations(): TseExplanationRepository = TseExplanationRepositoryImpl(engine, ::currentTimeStamp)

    fun lateSigning(): TseLateSigningRepository = db.seed.repository()

    fun auditRows(): AuditWriteRepository = db.seed.repository()

    /** The real transaction-audit service on the engine (`testTransactionAuditService`). */
    fun auditService(json: Json = Json): TransactionAuditServiceImpl =
        TransactionAuditServiceImpl(TransactionAuditRepositoryImpl(engine), auditRows(), engine.transactor, json)

    /** The real Vorgang status writer over the ecr and Kassenbuch repositories (`testVorgangStatusWriter`). */
    fun vorgangStatusWriter(): TseVorgangStatusWriter =
        TseVorgangStatusWriter(
            bills = db.seed.repository(),
            orders = db.seed.repository(),
            cancellations = db.seed.repository(),
            kassenbuch = db.seed.repository(),
        )

    /** The real Vorgang signer over [provider] (`testTseVorgangSigner`, same parameters). */
    fun vorgangSigner(
        provider: TseSignProvider,
        repository: TseTransactionRepository,
        auditService: TransactionAuditService,
        explanations: TseExplanationRepository = explanations(),
        tx: Transactor = engine.transactor,
    ): TseVorgangSigner = TseVorgangSigner(provider, repository, auditService, explanations, tx)

    fun terminalRepository(): TerminalRepositoryImpl = TerminalRepositoryImpl(engine)

    /** The real `OperationAuditor` (`testOperationAuditor`). */
    fun operationAuditor(): org.example.project.utils.errorHandling.OperationAuditor =
        org.example.project.utils.errorHandling
            .OperationAuditor(engine.transactor, auditRows(), db.seed.repository())

    /** The Kassen-Stammdaten sources (`testKassenSources`). */
    fun kassenSources(): org.example.project.features.zBon.domain.KassenStammdatenSnapshot.Sources =
        org.example.project.features.zBon.domain.KassenStammdatenSnapshot.Sources(
            config = db.seed.repository(),
            shops = db.seed.repository(),
            zBons = db.seed.repository(),
            terminals = terminalRepository(),
        )

    /** A `TseTerminalFiscalGateway` over [tse] (`testTerminalFiscalGateway`). */
    fun terminalFiscalGateway(tse: org.example.project.features.tse.domain.provider.TseAdminProvider) =
        org.example.project.features.tse.data.service
            .TseTerminalFiscalGateway(tse, db.seed.repository(), db.seed.repository(), kassenSources())

    /** The four bill repositories on the engine (`testBillRepositories`). */
    fun billRepositories(): TestBillRepositories =
        TestBillRepositories(
            bills = BillRepositoryImpl(engine, BillNumberAllocator(BillNumberSequenceRepositoryImpl(engine), engine)),
            vatDetails = BillVatDetailRepositoryImpl(engine),
            payments = PaymentRepositoryImpl(engine),
            billPromotions = BillPromotionRepositoryImpl(engine),
        )

    /** The four order repositories on the engine (`testOrderRepositories`). */
    fun orderRepositories(): TestOrderRepositories =
        TestOrderRepositories(
            orders = OrderRepositoryImpl(engine, ::currentTimeStamp),
            orderItems = OrderItemRepositoryImpl(engine, ::currentTimeStamp),
            cancellations = CancellationRepositoryImpl(engine, ::currentTimeStamp),
            itemTransfers = ItemTransferRepositoryImpl(engine, ::currentTimeStamp),
        )

    /** The real queue service with [provider] as the device and [audit] as the audit service (`testQueueService`). */
    @Suppress("LongParameterList") // the replaceable collaborators of the H2 helper, each passed through
    fun queueService(
        provider: TseSignProvider,
        audit: TransactionAuditService,
        signer: TseVorgangSigner? = null,
        statusWriter: TseVorgangStatusWriter = vorgangStatusWriter(),
        auditRows: AuditWriteRepository = auditRows(),
        lateSigningRepository: TseLateSigningRepository = lateSigning(),
        transactions: TseTransactionRepository = transactionRepository(),
        explanations: TseExplanationRepository = explanations(),
        queueRepository: org.example.project.features.tse.domain.repository.TseSigningQueueRepository = queueRepository(),
    ): TseSigningQueueServiceImpl =
        TseSigningQueueServiceImpl(
            queueRepository = queueRepository,
            tseTransactionRepository = transactions,
            tseSignClient = provider,
            transactionAuditService = audit,
            statusWriter = statusWriter,
            tx = engine.transactor,
            kassenbuch = db.seed.repository(),
            lateSigningRepository = lateSigningRepository,
            signer = signer ?: vorgangSigner(provider, transactions, audit, explanations),
            auditRows = auditRows,
            openTanrExplainer = TseOpenTanrExplainer(transactions, explanations),
        )

    /** The pending sweeper over [queueService] and the real queue, bill, VAT, payment and terminal repositories (`testPendingSweeper`). */
    fun pendingSweeper(queueService: TseSigningQueueService): TsePendingSweeper =
        TsePendingSweeper(
            queueRepository = queueRepository(),
            queueService = queueService,
            tx = engine.transactor,
            sources = PendingSweepSources(db.seed.repository(), db.seed.repository(), db.seed.repository(), db.seed.repository()),
        )
}

/** The fiscal wiring on this scope. */
val TestDbScope.fiscal: FiscalWiring get() = FiscalWiring(this)
