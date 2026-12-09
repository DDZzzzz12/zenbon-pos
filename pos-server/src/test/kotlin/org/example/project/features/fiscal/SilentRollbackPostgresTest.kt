package org.example.project.features.fiscal

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * [SilentRollbackScenarios] on real Postgres — the engine that turns a swallowed SQL failure into a
 * silent rollback of the whole transaction. Every test here failed on v1.2.2. Each test gets its
 * own TestDb database (step 5 S4d; it ran on `postgresTest`'s Exposed-built schema before, and an H2 twin kept only
 * the ordering halves in the default suite — both are now this one class on the fresh-install baseline).
 */
@Tag("testdb")
@DisplayName("Swallowed SQL failures on fiscal paths do not silently roll back (Postgres)")
class SilentRollbackPostgresTest {
    @Test
    fun `a failing favourites recalculation does not lose the closing`() =
        SilentRollbackScenarios.`a failing favourites recalculation does not lose the closing`()

    @Test
    fun `a failing Z-Bon PDF does not lose the closing`() = SilentRollbackScenarios.`a failing Z-Bon PDF does not lose the closing`()

    @Test
    fun `the transfer target is read before the closing transaction opens`() =
        SilentRollbackScenarios.`the transfer target is read before the closing transaction opens`()

    @Test
    fun `a failing audit insert fails the cancel visibly`() = SilentRollbackScenarios.`a failing audit insert fails the cancel visibly`()

    @Test
    fun `a failing TSE_QUEUE_SIGNED audit does not roll back the signed bookkeeping`() =
        SilentRollbackScenarios.`a failing TSE_QUEUE_SIGNED audit does not roll back the signed bookkeeping`()

    @Test
    fun `one failing enqueue does not undo the rest of the sweep`() = SilentRollbackScenarios.`one failing enqueue does not undo the rest of the sweep`()
}
