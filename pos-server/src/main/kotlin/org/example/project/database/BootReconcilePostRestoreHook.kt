package org.example.project.database

import org.example.project.db.DatabaseEngine
import org.example.project.features.backup.domain.service.PostRestoreHook

/**
 * Runs the boot reconcile ([BootSeeds.reconcileAfterRestore]) right after a restore commits, so a restored
 * older archive gets the system-group, location-type and release-marker state of this build without a restart:
 * without it, a v1.1.x backup gave cashiers back document-read and voucher-report rights until the next boot.
 *
 * The engine comes from the caller ([engine], Koin in production), not from `DatabaseFactory`, so a hook can run on
 * any engine (a SQLite installation in a test) without the process-wide factory being initialised.
 */
class BootReconcilePostRestoreHook(
    private val engine: () -> DatabaseEngine,
) : PostRestoreHook {
    override suspend fun afterRestoreCommitted() = BootSeeds.reconcileAfterRestore(engine())
}
