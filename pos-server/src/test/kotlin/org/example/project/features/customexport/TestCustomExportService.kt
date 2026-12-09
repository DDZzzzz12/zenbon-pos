package org.example.project.features.customexport

import kotlinx.coroutines.runBlocking
import org.example.project.features.customexport.data.repository.ExportQueryRepository
import org.example.project.features.customexport.data.service.CustomExportServiceImpl
import org.example.project.features.customexport.domain.repository.ExportDefinitionRepository
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.seed.TestDbScope

/**
 * The one place tests build a [CustomExportServiceImpl]: the repositories of this scope's engine, as `reposModuleOn`
 * and `ServicesModule` wire them (step 5 S4f). The three caps default to production's.
 */
fun TestDbScope.customExportService(
    rowCap: Int = CustomExportServiceImpl.DEFAULT_ROW_CAP,
    maxJoinedTables: Int = CustomExportServiceImpl.DEFAULT_MAX_JOINED_TABLES,
    maxAggregateColumns: Int = CustomExportServiceImpl.DEFAULT_MAX_AGGREGATE_COLUMNS,
): CustomExportServiceImpl =
    CustomExportServiceImpl(
        tx = engine.transactor,
        definitions = seed.repository<ExportDefinitionRepository>(),
        shops = seed.repository<ShopInfoRepository>(),
        queries = seed.repository<ExportQueryRepository>(),
        engineKind = engine.kind,
        rowCap = rowCap,
        maxJoinedTables = maxJoinedTables,
        maxAggregateColumns = maxAggregateColumns,
    )

/**
 * A custom-export test on its own `TestDb` database: boot defaults and one shop (`TestData.createShopInfo`'s
 * defaults) seeded, then [block] with that shop's id, inside `runBlocking`. The database is dropped afterwards.
 */
fun exportTest(block: suspend TestDbScope.(shopId: Long) -> Unit) {
    TestDbScope.open().use { db ->
        val shopId = db.seed.shop().shopId
        runBlocking { db.block(shopId) }
    }
}
