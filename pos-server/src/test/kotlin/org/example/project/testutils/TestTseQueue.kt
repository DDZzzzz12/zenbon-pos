package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.audit.domain.repository.AuditWriteRepository
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.tse.data.repository.TseSigningQueueRepositoryImpl
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.features.tse.data.service.PendingSweepSources
import org.example.project.features.tse.data.service.TsePendingSweeper
import org.example.project.features.tse.data.service.TseSigningQueueServiceImpl
import org.example.project.features.tse.data.service.TseVorgangSigner
import org.example.project.features.tse.data.service.TseVorgangStatusWriter
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.service.TseSigningQueueService

/** The real signing-queue repository over the engine, as the server wires it. */
fun testQueueRepository(): TseSigningQueueRepositoryImpl = TseSigningQueueRepositoryImpl(DatabaseFactory.engine())

/** The real Vorgang status writer over the ecr and Kassenbuch repositories on the engine, as the server wires it. */
fun testVorgangStatusWriter(): TseVorgangStatusWriter {
    val orders = testOrderRepositories()
    return TseVorgangStatusWriter(
        bills = testBillRepositories().bills,
        orders = orders.orders,
        cancellations = orders.cancellations,
        kassenbuch = KassenbuchRecordRepositoryImpl(DatabaseFactory.engine()),
    )
}

/**
 * The real queue service over the engine, as the server wires it, with [provider] as the device and [audit]
 * as the audit service. [signer] defaults to the real signer over the same provider; [statusWriter] and [auditRows]
 * can be replaced to inject a failure.
 */
fun testQueueService(
    provider: TseSignProvider,
    audit: TransactionAuditService,
    signer: TseVorgangSigner? = null,
    statusWriter: TseVorgangStatusWriter = testVorgangStatusWriter(),
    auditRows: AuditWriteRepository = AuditWriteRepositoryImpl(DatabaseFactory.engine()),
): TseSigningQueueServiceImpl {
    val engine = DatabaseFactory.engine()
    val transactions = TseTransactionRepositoryImpl(engine)
    return testTseSigningQueueService(
        queueRepository = testQueueRepository(),
        tseTransactionRepository = transactions,
        tseSignClient = provider,
        transactionAuditService = audit,
        statusWriter = statusWriter,
        tx = engine.transactor,
        kassenbuch = KassenbuchRecordRepositoryImpl(engine),
        signer = signer ?: testTseVorgangSigner(provider, transactions, audit, tx = engine.transactor),
        auditRows = auditRows,
    )
}

/** The pending sweeper over [queueService] and the real queue, bill, VAT, payment and terminal repositories on the engine, as the server wires it. */
fun testPendingSweeper(queueService: TseSigningQueueService): TsePendingSweeper {
    val bills = testBillRepositories()
    return TsePendingSweeper(
        queueRepository = testQueueRepository(),
        queueService = queueService,
        tx = DatabaseFactory.engine().transactor,
        sources = PendingSweepSources(bills.bills, bills.vatDetails, bills.payments, testTerminalRepository()),
    )
}
