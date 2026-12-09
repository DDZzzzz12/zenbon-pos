package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.db.Transactor
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.tse.data.service.TseVorgangSigner
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.repository.TseExplanationRepository
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.features.tse.findings.TseExplanationRepositoryImpl
import org.example.project.utils.formatter.currentTimeStamp

/** The real Vorgang signer over [provider], with its explanation store and transactor on the engine unless given. */
fun testTseVorgangSigner(
    provider: TseSignProvider,
    repository: TseTransactionRepository,
    auditService: TransactionAuditService,
    explanations: TseExplanationRepository = TseExplanationRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp),
    tx: Transactor = DatabaseFactory.engine().transactor,
): TseVorgangSigner = TseVorgangSigner(provider, repository, auditService, explanations, tx)
