package org.example.project.testutils.seed

import io.ktor.client.HttpClient
import io.ktor.server.routing.Route
import io.ktor.server.testing.ApplicationTestBuilder
import org.example.project.testutils.testApp
import org.koin.core.module.Module

/**
 * `testApp` on a fresh [TestDbScope]: the whole app graph runs on the scope's engine (`testApp(engine = …)`), [setupData] seeds through the scope once Koin is up (where `testApp`'s own `setupData` runs),
 * and [block] gets the client and the scope. The scope is closed afterwards, pass or fail.
 */
fun testDbApp(
    setupData: (TestDbScope) -> Unit = {},
    extraRoutes: (Route.() -> Unit)? = null,
    overrides: List<Module> = emptyList(),
    bootDefaults: Boolean = true,
    block: suspend ApplicationTestBuilder.(client: HttpClient, db: TestDbScope) -> Unit,
) {
    TestDbScope.open(bootDefaults).use { scope ->
        testApp(
            setupData = { setupData(scope) },
            extraRoutes = extraRoutes,
            overrides = overrides,
            engine = { scope.engine },
            pool = scope.pool?.let { pool -> { pool } },
        ) { client -> block(client, scope) }
    }
}
