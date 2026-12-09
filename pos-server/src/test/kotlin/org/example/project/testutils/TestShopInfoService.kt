package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.setup.data.service.ShopInfoServiceImpl
import org.example.project.features.zBon.domain.FiscalShopIdentityGuard
import org.example.project.utils.errorHandling.OperationAuditor

/** The real shop-info service over the engine, as the server wires it. */
fun testShopInfoService(): ShopInfoServiceImpl {
    val engine = DatabaseFactory.engine()
    return ShopInfoServiceImpl(
        repository = testShopInfoRepository(),
        identityGuard = FiscalShopIdentityGuard(testOpenBusinessCheck(), testZBonRecordRepository()),
        tx = engine.transactor,
        auditor = OperationAuditor(engine.transactor, AuditWriteRepositoryImpl(engine), AuditActorLookupImpl(engine)),
    )
}
