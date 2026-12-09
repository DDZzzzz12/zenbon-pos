package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.utils.errorHandling.OperationAuditor

/** The real [OperationAuditor] over the engine, as the server wires it. */
fun testOperationAuditor(): OperationAuditor {
    val engine = DatabaseFactory.engine()
    return OperationAuditor(engine.transactor, AuditWriteRepositoryImpl(engine), AuditActorLookupImpl(engine))
}
