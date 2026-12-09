package org.example.project.testutils.seed

import kotlinx.coroutines.runBlocking
import org.example.project.database.BootSeeds
import org.example.project.db.DatabaseEngine

/**
 * What a fresh install's boot seeds (`BootSeeds.bootstrapInitialData`), for a test database that holds the schema
 * only ([org.example.project.testutils.TestDb]; decision D4: the boot data is explicit, never baked into the template).
 * Runs the production seed steps themselves, in boot's order and each in its own write transaction on [engine]:
 *
 * 1. the five well-known location types (ids 1–5, the VOUCHER and QUICK_SALE ones flagged system);
 * 2. the system permission groups, reconciled with `CapabilityBundles`;
 * 3. every existing shop's fiscal Ladenkasse (none before a shop exists; a shop created later gets its book from the
 *    production path that needs it, as on a fresh install);
 * 4. the shared login-less terminal-device employee in its group.
 *
 * Not seeded: the release notes (boot skips them on H2, so no H2-era test had them; a test that needs one seeds it) and
 * boot's legacy backfills (invoices, suppliers, statement accounts, the shop's bank account), which have nothing to
 * do on an empty database.
 *
 * Call it first, before the test's own rows, so the seeded ids come first as they do on a booted install.
 */
object BootDefaults {
    fun seed(engine: DatabaseEngine) {
        step(engine) { BootSeeds.seedLocationTypes(engine) }
        step(engine) { BootSeeds.reconcileSystemGroups(engine) }
        step(engine) { BootSeeds.seedFiscalCashBooks(engine) }
        step(engine) { BootSeeds.seedTerminalDeviceEmployee(engine) }
    }

    private fun step(
        engine: DatabaseEngine,
        block: () -> Unit,
    ) = runBlocking { engine.transactor.run(write = true, block = block) }
}
