package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.db.Transactor
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.audit.domain.repository.AuditWriteRepository
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.tse.data.repository.TseLateSigningRepositoryImpl
import org.example.project.features.tse.data.service.TseOpenTanrExplainer
import org.example.project.features.tse.data.service.TseSigningQueueServiceImpl
import org.example.project.features.tse.data.service.TseVorgangSigner
import org.example.project.features.tse.data.service.TseVorgangStatusWriter
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.repository.TseExplanationRepository
import org.example.project.features.tse.domain.repository.TseLateSigningRepository
import org.example.project.features.tse.domain.repository.TseSigningQueueRepository
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.features.tse.findings.TseExplanationRepositoryImpl
import org.example.project.utils.formatter.currentTimeStamp

/**
 * The real signing-queue service, with its late-signing store and audit-row writer on the engine unless given,
 * and [signer] the real signer over [tseSignClient] on [tx] unless given. Every other collaborator is the caller's.
 */
@Suppress("LongParameterList") // the service's own collaborators, each passed through
fun testTseSigningQueueService(
    queueRepository: TseSigningQueueRepository,
    tseTransactionRepository: TseTransactionRepository,
    tseSignClient: TseSignProvider,
    transactionAuditService: TransactionAuditService,
    statusWriter: TseVorgangStatusWriter,
    tx: Transactor,
    kassenbuch: KassenbuchRecordRepository,
    lateSigningRepository: TseLateSigningRepository = TseLateSigningRepositoryImpl(DatabaseFactory.engine()),
    signer: TseVorgangSigner = testTseVorgangSigner(tseSignClient, tseTransactionRepository, transactionAuditService, tx = tx),
    auditRows: AuditWriteRepository = AuditWriteRepositoryImpl(DatabaseFactory.engine()),
    explanations: TseExplanationRepository = TseExplanationRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp),
): TseSigningQueueServiceImpl =
    TseSigningQueueServiceImpl(
        queueRepository = queueRepository,
        tseTransactionRepository = tseTransactionRepository,
        tseSignClient = tseSignClient,
        transactionAuditService = transactionAuditService,
        statusWriter = statusWriter,
        tx = tx,
        kassenbuch = kassenbuch,
        lateSigningRepository = lateSigningRepository,
        signer = signer,
        auditRows = auditRows,
        openTanrExplainer = TseOpenTanrExplainer(tseTransactionRepository, explanations),
    )
