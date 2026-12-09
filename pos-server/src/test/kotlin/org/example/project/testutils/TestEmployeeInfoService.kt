package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.employee.data.service.EmployeeInfoServiceImpl
import org.example.project.utils.errorHandling.OperationAuditor

/** The real personnel-record service over the engine, as the server wires it. */
fun testEmployeeInfoService(): EmployeeInfoServiceImpl {
    val engine = DatabaseFactory.engine()
    return EmployeeInfoServiceImpl(
        employeeInfoRepository = testEmployeeInfoRepository(),
        employeeRepository = testEmployeeRepository(),
        tx = engine.transactor,
        auditor = OperationAuditor(engine.transactor, AuditWriteRepositoryImpl(engine), AuditActorLookupImpl(engine)),
    )
}
