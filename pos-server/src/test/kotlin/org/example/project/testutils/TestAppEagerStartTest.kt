package org.example.project.testutils

import org.example.project.db.DatabaseEngine
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Guard for [testApp]'s ordering contract (through [testDbApp], which wraps it): `setupData` runs BEFORE the trailing
 * block, against an app whose graph is up on a database that is still open.
 *
 * Ktor's `testApplication` starts the `application { }` module lazily — on the first client request, or failing that
 * only at the very end of `runTestApplication`. Without the eager `startApplication()` in [testApp], a trailing block
 * issuing no HTTP request ran `setupData` only *after* the teardown had already fired, which forced ~35 test classes to
 * keep every assertion inside `setupData` behind an empty `{ _ -> }` block, because anything in the block ran against an
 * unconnected database. Removing the call makes this test fail: `setupData` is then not run, or runs after the block.
 *
 * On TestDb since step 5 S4r (the original asserted `DatabaseFactory.isInitialized()`; here the app's Koin must hold
 * the scope's engine, and a row written in `setupData` must be readable from the block).
 */
@Tag("testdb")
@DisplayName("testApp runs setupData before the trailing block, against a live database")
class TestAppEagerStartTest {
    @Test
    fun `setupData runs before the trailing block against a live database`() {
        val events = mutableListOf<String>()
        var appEngineIsTheScopes = false
        var setupRowVisibleInBlock = false

        testDbApp(
            setupData = { db ->
                events += "setupData"
                db.seed.admin(employeeNumber = "EAGER_ADM", username = "eager_adm")
            },
        ) { _, db ->
            events += "block"
            appEngineIsTheScopes = GlobalContext.get().get<DatabaseEngine>() === db.engine
            setupRowVisibleInBlock = db.seed.employeeByUsername("eager_adm").employeeNumber == "EAGER_ADM"
        }

        assertEquals(listOf("setupData", "block"), events, "setupData must run BEFORE the trailing block")
        assertTrue(appEngineIsTheScopes, "the app graph must be up on the scope's engine inside the trailing block")
        assertTrue(setupRowVisibleInBlock, "a row created in setupData must be readable from the trailing block")
    }
}
