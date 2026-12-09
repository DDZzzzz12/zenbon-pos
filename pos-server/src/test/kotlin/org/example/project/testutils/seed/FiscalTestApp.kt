package org.example.project.testutils.seed

import io.ktor.client.HttpClient
import io.ktor.server.routing.Route
import io.ktor.server.testing.ApplicationTestBuilder
import org.example.project.testutils.testApp
import org.koin.core.module.Module

/**
 * `testApp` on a [FiscalTestDb] of its own (step 5, S4b): the database is opened (boot defaults seeded) before the
 * application starts, the app's repositories and transactor run on its engine (`testApp(engine = …)`), [setupData] seeds it once Koin is up, and [block] gets the client and the database. The database
 * is closed when the application has stopped.
 */
fun fiscalTestApp(
    setupData: FiscalTestDb.() -> Unit = {},
    overrides: List<Module> = emptyList(),
    extraRoutes: (Route.() -> Unit)? = null,
    block: suspend ApplicationTestBuilder.(HttpClient, FiscalTestDb) -> Unit,
) = FiscalTestDb.open().use { db ->
    testApp(setupData = { db.setupData() }, extraRoutes = extraRoutes, overrides = overrides, engine = { db.engine }, pool = { db.handle.pool }) { client ->
        block(client, db)
    }
}
