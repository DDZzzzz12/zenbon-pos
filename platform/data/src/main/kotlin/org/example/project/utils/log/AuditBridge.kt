package org.example.project.utils.log

import org.example.project.db.DatabaseEngine
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.utils.errorHandling.OperationAuditor

/**
 * The audit write side of the two static legacy helpers ([EntryLogHelper], `ExceptionConverter`), and the
 * [OperationAuditor] they both delegate to. They are objects, so they cannot take the repositories by injection;
 * the server installs its [DatabaseEngine] here once at boot ([install], from the engine's Koin binding), and so does
 * a test that calls the helpers without Koin. No production path reaches the helpers any more (services audit through
 * an injected [OperationAuditor]); they serve the legacy tests until those move off them.
 */
object AuditBridge {
    @Volatile
    private var installed: OperationAuditor? = null

    /** Points the helpers at [engine]. Called again (a new test, a restarted Koin), it replaces the previous one. */
    fun install(engine: DatabaseEngine) {
        installed = OperationAuditor(engine.transactor, AuditWriteRepositoryImpl(engine), AuditActorLookupImpl(engine))
    }

    val auditor: OperationAuditor
        get() = checkNotNull(installed) { "AuditBridge.install(engine) was not called: no audit engine" }
}
