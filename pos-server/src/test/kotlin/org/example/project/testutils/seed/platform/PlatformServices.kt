package org.example.project.testutils.seed.platform

import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.auth.data.repository.RefreshTokenRepositoryImpl
import org.example.project.features.auth.data.service.RefreshTokenServiceImpl
import org.example.project.features.employee.data.service.EmployeeInfoServiceImpl
import org.example.project.features.employee.data.service.EmployeeServiceImpl
import org.example.project.features.employee.data.service.GroupCapabilityResolver
import org.example.project.features.employee.domain.service.StaffRosterListener
import org.example.project.features.setup.data.service.InitialSetupServiceImpl
import org.example.project.features.setup.data.service.ShopInfoServiceImpl
import org.example.project.features.zBon.domain.FiscalShopIdentityGuard
import org.example.project.features.zBon.domain.OpenBusinessCheck
import org.example.project.testutils.seed.TestDbScope
import org.example.project.utils.errorHandling.OperationAuditor

// Platform services built by hand on a [TestDbScope] (step 5 S4g), wired as the server wires them: the TestDb twins of
// `testOperationAuditor`, `testGroupCapabilityResolver` and `testEmployeeInfoService`, and the employee service as the employee tests
// built it, for a test without an app.

fun TestDbScope.operationAuditor(): OperationAuditor = OperationAuditor(engine.transactor, AuditWriteRepositoryImpl(engine), AuditActorLookupImpl(engine))

fun TestDbScope.groupCapabilityResolver(): GroupCapabilityResolver = GroupCapabilityResolver(seed.repository(), engine.transactor)

fun TestDbScope.employeeInfoService(): EmployeeInfoServiceImpl =
    EmployeeInfoServiceImpl(
        employeeInfoRepository = seed.repository(),
        employeeRepository = seed.repository(),
        tx = engine.transactor,
        auditor = operationAuditor(),
    )

/** `EmployeeServiceImpl` on the scope's engine, with a refresh-token service that never expires and [listeners]. */
fun TestDbScope.employeeService(
    listeners: List<StaffRosterListener> = emptyList(),
    resolver: GroupCapabilityResolver = groupCapabilityResolver(),
): EmployeeServiceImpl =
    EmployeeServiceImpl(
        seed.repository(),
        seed.repository(),
        RefreshTokenServiceImpl(RefreshTokenRepositoryImpl(engine), engine.transactor) { 0L },
        resolver,
        seed.repository(),
        listeners,
        engine.transactor,
        operationAuditor(),
        engine,
    )

/** The setup wizard's service on the scope's engine, wired as the setup tests built it on the engine. */
fun TestDbScope.initialSetupService(configManager: IShopConfigurationManager = ShopConfigurationManager): InitialSetupServiceImpl =
    InitialSetupServiceImpl(
        seed.repository(),
        seed.repository(),
        seed.repository(),
        seed.repository(),
        seed.repository(),
        seed.repository(),
        engine.transactor,
        configManager,
        engine,
    )

/** `OpenBusinessCheck` over the scope's record repositories, as `testOpenBusinessCheck` built it on the engine. */
fun TestDbScope.openBusinessCheck(): OpenBusinessCheck = OpenBusinessCheck(seed.repository(), seed.repository(), seed.repository(), seed.repository())

/** `ShopInfoServiceImpl` with its fiscal identity guard, as `testShopInfoService` built it on the engine. */
fun TestDbScope.shopInfoService(): ShopInfoServiceImpl =
    ShopInfoServiceImpl(
        repository = seed.repository(),
        identityGuard = FiscalShopIdentityGuard(openBusinessCheck(), seed.repository()),
        tx = engine.transactor,
        auditor = operationAuditor(),
    )
