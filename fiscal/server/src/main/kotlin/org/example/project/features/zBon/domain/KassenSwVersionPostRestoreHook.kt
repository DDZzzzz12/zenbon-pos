package org.example.project.features.zBon.domain

import org.example.project.features.backup.domain.service.PostRestoreHook

/**
 * Boot-time [KassenSwVersionSync] after a restore into a running server: the archive carries the
 * version of the installation that wrote it, and there is no boot after the restore to rewrite it.
 */
class KassenSwVersionPostRestoreHook(
    private val sync: KassenSwVersionSync,
) : PostRestoreHook {
    override suspend fun afterRestoreCommitted() {
        sync.syncToRunningBinary()
    }
}
